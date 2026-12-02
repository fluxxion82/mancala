package ai.sterling

/**
 * The uncompressed `mancala_weights.bin` for tests that need the real network.
 * The file's path is injected by `engine/build.gradle.kts`.
 */
internal expect fun loadTestWeightBytes(): ByteArray
