package ai.sterling

import ai.sterling.engine.ml.NeuralNetEngine
import ai.sterling.model.Game
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/**
 * Pins the network's outputs, bit for bit, on a fixed set of positions.
 *
 * Each expected entry holds the raw IEEE-754 bits of what
 * [NeuralNetEngine.policyAndValue] returned with `neuralWeight = 1`: the six priors
 * (after the legal-move softmax and tactical shaping), then the value. The table was
 * recorded from the engine before its forward pass was optimized, and the JVM and
 * Kotlin/Wasm produced the same bits. The test runs on both targets, so it guards two
 * things: an optimization must not change any output, and the two targets must keep
 * agreeing with each other.
 *
 * If a deliberate change to the network, the weights, the feature encoding or the
 * tactical priors moves these numbers, record the table again. Do not loosen the
 * comparison to a tolerance.
 */
class NeuralNetGoldenOutputsTest {

    private class G(
        val pockets: IntArray,
        val playerOneToMove: Boolean,
        val priorBits: IntArray,
        val valueBits: Int,
    )

    @Test
    fun policyAndValueMatchGoldenBitsOnEveryPosition() = runTest {
        val engine = NeuralNetEngine.create(searchDepth = 1, weightBytes = loadTestWeightBytes())
        val mismatches = mutableListOf<String>()
        for ((index, g) in golden.withIndex()) {
            val game = Game.newGameWithPosition(g.pockets.toList(), g.playerOneToMove)
            val (priors, value) = engine.policyAndValue(game.board, g.playerOneToMove, neuralWeight = 1.0f)
            val priorBits = IntArray(6) { priors[it].toRawBits() }
            if (!priorBits.contentEquals(g.priorBits) || value.toRawBits() != g.valueBits) {
                mismatches += "position $index ${g.pockets.toList()} playerOneToMove=${g.playerOneToMove}: " +
                    "priors ${priors.toList()}, expected ${g.priorBits.map { Float.fromBits(it) }}; " +
                    "value $value, expected ${Float.fromBits(g.valueBits)}"
            }
        }
        assertEquals(emptyList(), mismatches, "outputs changed on ${mismatches.size} of ${golden.size} positions")
    }

    // The opening, a midgame position, the two sides of an extra-turn endgame, then 27
    // positions sampled from random playouts across all phases of the game.
    private val golden = listOf(
        G(intArrayOf(4, 4, 4, 4, 4, 4, 0, 4, 4, 4, 4, 4, 4, 0), true, intArrayOf(1016787116, 1016787116, 1063766629, 1016787116, 1016787116, 1016787116), 1061462207),
        G(intArrayOf(2, 6, 6, 6, 1, 1, 2, 1, 1, 8, 6, 6, 0, 2), true, intArrayOf(1033123442, 1044972958, 1024678914, 1017199975, 1017199975, 1059581490), -1082142299),
        G(intArrayOf(0, 0, 0, 0, 1, 1, 21, 3, 0, 0, 0, 1, 2, 19), true, intArrayOf(0, 0, 0, 0, 1017159842, 1065024251), 1023862290),
        G(intArrayOf(0, 0, 0, 0, 0, 2, 21, 3, 0, 0, 0, 1, 2, 19), false, intArrayOf(1062538839, 0, 0, 0, 1017227988, 1041731916), 1065353216),
        G(intArrayOf(0, 6, 0, 0, 8, 7, 7, 3, 0, 2, 0, 1, 3, 11), true, intArrayOf(0, 1060433356, 0, 0, 1048060187, 1028693719), -1085767546),
        G(intArrayOf(0, 1, 0, 2, 0, 0, 26, 0, 0, 0, 1, 0, 0, 18), true, intArrayOf(0, 1065024250, 0, 1017159866, 0, 0), 1065353216),
        G(intArrayOf(0, 0, 0, 0, 2, 0, 19, 0, 0, 0, 11, 9, 1, 6), true, intArrayOf(0, 0, 0, 0, 1065353216, 0), 1064414729),
        G(intArrayOf(1, 0, 3, 0, 2, 0, 6, 1, 7, 5, 1, 8, 1, 13), false, intArrayOf(1016535830, 1016535830, 1016535830, 1016535830, 1016535830, 1063805892), 1065351624),
        G(intArrayOf(9, 2, 0, 10, 0, 3, 5, 1, 0, 3, 1, 8, 0, 6), true, intArrayOf(1062102656, 1017196640, 0, 1036825101, 0, 1033358805), -1082399870),
        G(intArrayOf(2, 4, 7, 7, 0, 0, 3, 1, 0, 8, 3, 8, 2, 3), true, intArrayOf(1023684871, 1043690286, 1043545753, 1058902143, 0, 0), -1082775669),
        G(intArrayOf(0, 0, 3, 1, 2, 2, 11, 0, 1, 1, 12, 0, 3, 12), false, intArrayOf(0, 1023777711, 1034066448, 1061474935, 0, 1039402078), 1043981694),
        G(intArrayOf(1, 0, 0, 1, 0, 4, 19, 0, 0, 0, 1, 1, 3, 18), true, intArrayOf(1064611869, 0, 0, 1017176325, 0, 1019812747), 1065353188),
        G(intArrayOf(1, 3, 0, 6, 2, 1, 10, 2, 7, 1, 2, 5, 0, 8), false, intArrayOf(1044506970, 1055997535, 1017312248, 1042712292, 1042330761, 0), -1093059813),
        G(intArrayOf(5, 5, 5, 4, 4, 0, 1, 5, 5, 5, 4, 4, 0, 1), true, intArrayOf(1032284981, 1063260579, 1017121354, 1017121354, 1017121354, 0), -1082179288),
        G(intArrayOf(0, 2, 0, 8, 2, 0, 11, 6, 0, 0, 1, 5, 1, 12), false, intArrayOf(1033107531, 0, 0, 1016972700, 1016972700, 1063494813), -1098580374),
        G(intArrayOf(7, 0, 0, 2, 7, 2, 4, 8, 5, 0, 1, 2, 7, 3), false, intArrayOf(1017229953, 1041319910, 0, 1017229953, 1061753707, 1023932215), 1052311699),
        G(intArrayOf(2, 1, 2, 0, 0, 1, 16, 0, 2, 2, 4, 2, 2, 14), true, intArrayOf(1016971111, 1016971111, 1053844285, 0, 0, 1057878636), 1065264018),
        G(intArrayOf(1, 2, 2, 3, 0, 9, 4, 0, 5, 1, 3, 2, 2, 14), true, intArrayOf(1017169223, 1026491885, 1045498400, 1059579118, 0, 1033834511), -1082235292),
        G(intArrayOf(5, 1, 6, 5, 0, 6, 1, 5, 5, 1, 5, 0, 6, 2), false, intArrayOf(1020575779, 1058406073, 1017283335, 1051532061, 0, 1022833628), -1103910924),
        G(intArrayOf(1, 2, 1, 1, 0, 2, 13, 1, 0, 1, 1, 1, 6, 18), true, intArrayOf(1017117214, 1017117214, 1024933233, 1027617460, 0, 1063291227), -1082131906),
        G(intArrayOf(5, 4, 4, 4, 0, 1, 2, 6, 6, 0, 5, 5, 5, 1), false, intArrayOf(1050030840, 1035377702, 0, 1024359677, 1028869876, 1057486401), 1058236328),
        G(intArrayOf(1, 4, 0, 0, 0, 0, 9, 0, 2, 1, 0, 2, 0, 29), true, intArrayOf(1063313789, 1039725588, 0, 0, 0, 0), -1082131761),
        G(intArrayOf(0, 1, 1, 1, 4, 1, 15, 0, 6, 5, 0, 0, 10, 4), true, intArrayOf(0, 1016874557, 1016874557, 1016874557, 1016874557, 1064073016), 1065353196),
        G(intArrayOf(1, 7, 0, 1, 1, 1, 20, 1, 0, 0, 0, 3, 0, 13), true, intArrayOf(1016606043, 1016606043, 0, 1016606043, 1016606043, 1064106581), 1065353216),
        G(intArrayOf(5, 4, 4, 4, 4, 0, 1, 5, 5, 5, 0, 5, 5, 1), true, intArrayOf(1039622613, 1054799689, 1051914100, 1031862804, 1023414871, 0), 1061988660),
        G(intArrayOf(1, 0, 0, 4, 2, 0, 13, 1, 0, 3, 8, 1, 0, 15), false, intArrayOf(1035067238, 0, 1053720987, 1029970219, 1055425383, 0), 1065344054),
        G(intArrayOf(1, 0, 8, 2, 0, 6, 10, 2, 1, 0, 1, 11, 0, 6), false, intArrayOf(1030525298, 1032149618, 0, 1017176315, 1062962322, 0), 1062054752),
        G(intArrayOf(0, 0, 0, 4, 0, 0, 23, 0, 0, 0, 0, 1, 0, 20), true, intArrayOf(0, 0, 0, 1065353216, 0, 0), 1065353216),
        G(intArrayOf(3, 6, 0, 0, 3, 0, 10, 1, 3, 4, 5, 6, 0, 7), false, intArrayOf(1017328615, 1020589277, 1061840058, 1038591004, 1028544467, 0), -1082148320),
        G(intArrayOf(1, 4, 2, 1, 1, 4, 18, 0, 0, 0, 1, 0, 0, 16), true, intArrayOf(1016765859, 1061426724, 1016765859, 1016765859, 1023324403, 1041618486), 1065352972),
        G(intArrayOf(0, 0, 0, 0, 0, 3, 17, 1, 0, 1, 0, 0, 14, 12), true, intArrayOf(0, 0, 0, 0, 0, 1065353216), -1082130432),
    )
}
