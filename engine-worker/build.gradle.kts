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
