import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// The engine as a Web Worker: an executable Kotlin/Wasm module whose main() starts the
// engine's message loop (see runEngineWorker in :engine). No Compose and no DOM, so it
// boots in a Worker as it is.
plugins {
    kotlin("multiplatform")
}

group = "ai.sterling"
version = "1.0-SNAPSHOT"

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName = "mancala-engine-worker"
        browser()
        binaries.executable()
        // Kotlin/Wasm checks every array index itself (the default since Kotlin 2.4.20) so
        // that a bad index throws IndexOutOfBoundsException. The Wasm VM checks as well
        // and traps. The search is almost nothing but array reads, and without Kotlin's
        // check it runs about twice as many simulations in the same time (measured in
        // Chrome, Safari and Firefox; see the README). The cost: a bad index in the
        // worker becomes a trap that Kotlin code cannot catch. The engine's tests still run with the checks on.
        compilerOptions { freeCompilerArgs.add("-Xwasm-enable-array-range-checks=false") }
    }

    sourceSets {
        wasmJsMain.dependencies {
            implementation(project(":engine"))
        }
    }
}

// What a site has to serve: the compiler's own ES-module output (the .mjs loader, its two
// helper modules and the optimized .wasm). It is loadable as a module Worker as it is, so
// nothing here goes through webpack.
val engineWorkerDist by tasks.registering(Sync::class) {
    description = "Collects the files a site serves to run the engine in a Web Worker"
    group = "build"
    from(tasks.named("compileProductionExecutableKotlinWasmJsOptimize"))
    into(layout.buildDirectory.dir("engineWorker"))
}
