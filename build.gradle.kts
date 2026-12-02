import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.compose.compiler)
}

// Toolchain repositories are declared in settings.gradle.kts (FAIL_ON_PROJECT_REPOS);
// stop the Kotlin/Wasm plugin from adding its own, in every project that applies it.
allprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        afterEvaluate {
            extensions.findByType<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec>()
                ?.downloadBaseUrl?.set(null as String?)
            extensions.findByType<org.jetbrains.kotlin.gradle.targets.wasm.yarn.WasmYarnRootEnvSpec>()
                ?.downloadBaseUrl?.set(null as String?)
            extensions.findByType<org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenEnvSpec>()
                ?.downloadBaseUrl?.set(null as String?)
        }
    }
}

group = "ai.sterling"
version = "1.0-SNAPSHOT"

kotlin {
    jvm()

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName = "mancala"
        browser {
            // Karma's webpack bundle can't load the ES-module wasm test binary
            // ("Cannot use 'import.meta' outside a module"), and Compose's wasm
            // runtime won't start under Node. commonTest here (SowingPlanner) is pure
            // logic and runs in jvmTest; the engine's wasm tests run on Node.
            testTask { enabled = false }
        }
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                // Rules, model, search, NN inference and GameSession. api() so consumers
                // of ai.sterling:mancala (the website) keep seeing ai.sterling.model.*,
                // ai.sterling.engine.*, AiMode, MancalaBackendFactory, etc.
                api(project(":engine"))

                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material)
                implementation(compose.materialIconsExtended)
                implementation(compose.components.resources)

                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.lifecycle.viewmodel)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        val jvmMain by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlinx.coroutines.swing)
            }
        }
        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test-junit"))
                implementation("io.kotlintest:kotlintest-runner-junit5:3.3.2")
                runtimeOnly("org.junit.jupiter:junit-jupiter-engine:5.5.2")
                implementation("org.junit.jupiter:junit-jupiter-api:5.5.2")
                implementation("org.junit.jupiter:junit-jupiter-params:5.5.2")
            }
        }
        val wasmJsMain by getting {
            // No extra deps; wasm-side actuals only need stdlib + browser globals.
        }
    }
}

compose.resources {
    publicResClass = true
    generateResClass = always
    packageOfResClass = "ai.sterling.mancala.resources"
}

compose.desktop {
    application {
        mainClass = "MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "mancala"
            packageVersion = "1.0.0"
        }
    }
}

// Run once after retraining the model to regenerate the cross-platform weight blob:
//   ./gradlew convertWeights
// Reads model_source/mancala_weights.npz (the artifact from the Python training run)
// and writes the flat .bin into commonMain composeResources so it ships to every target.
val convertWeights by tasks.registering(JavaExec::class) {
    description = "Convert model_source/mancala_weights.npz → commonMain composeResources/files/mancala_weights.bin"
    group = "build"

    val jvmMainCompilation = kotlin.jvm().compilations.getByName("main")
    classpath = jvmMainCompilation.output.allOutputs + jvmMainCompilation.runtimeDependencyFiles
    mainClass.set("ai.sterling.build.WeightsConverterKt")
    dependsOn(jvmMainCompilation.compileTaskProvider)

    val npzIn = layout.projectDirectory.file("model_source/mancala_weights.npz")
    val binOut = layout.projectDirectory.file("src/commonMain/composeResources/files/mancala_weights.bin")
    inputs.file(npzIn)
    outputs.file(binOut)
    args(npzIn.asFile.absolutePath, binOut.asFile.absolutePath)
}

// Gzips mancala_weights.bin → mancala_weights.bin.gz next to it. The wasmJs target
// fetches the .gz via raw fetch() and decompresses with the browser's native
// DecompressionStream; JVM/desktop still reads the uncompressed .bin.
val compressWeights by tasks.registering {
    description = "Gzip src/commonMain/composeResources/files/mancala_weights.bin → mancala_weights.bin.gz"
    group = "build"

    val binIn = layout.projectDirectory.file("src/commonMain/composeResources/files/mancala_weights.bin")
    val gzOut = layout.projectDirectory.file("src/commonMain/composeResources/files/mancala_weights.bin.gz")
    inputs.file(binIn)
    outputs.file(gzOut)

    doLast {
        val src = binIn.asFile
        val dst = gzOut.asFile
        dst.parentFile.mkdirs()
        // Maximum compression — this runs once per retraining, so spend the CPU.
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { rawOut ->
                object : GZIPOutputStream(rawOut) {
                    init { def.setLevel(Deflater.BEST_COMPRESSION) }
                }.use { gzip -> input.copyTo(gzip) }
            }
        }
        logger.lifecycle("compressWeights: ${src.length()} → ${dst.length()} bytes")
    }
}

// Hashes the uncompressed weights so we can derive a version string for the
// IndexedDB cache key. The .bin contents fully determine the hash — retraining
// changes it, which forces a fresh download and overwrites the stale cache entry.
tasks.matching {
    // Cover all per-target processResources tasks so compressWeights runs before
    // the .gz lands in the build output.
    it.name == "processResources" ||
        it.name.endsWith("ProcessResources") ||
        it.name.endsWith("ProcessAllResources") ||
        it.name == "wasmJsProcessResources" ||
        it.name == "jvmProcessResources"
}.configureEach {
    dependsOn(compressWeights)
}

// Compose Resources copies composeResources/ into a generated dir first; depend on
// compressWeights so the .gz exists before that copy runs.
tasks.matching { it.name.startsWith("copyNonXmlValueResourcesFor") || it.name.startsWith("prepareComposeResources") }.configureEach {
    dependsOn(compressWeights)
}
