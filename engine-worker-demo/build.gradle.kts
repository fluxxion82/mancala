import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// A page that runs the same searches with the engine in a Web Worker or on the page's
// own thread, and reports how long the main thread was blocked in each case. It is the
// public proof that :engine-worker runs in a real browser, and the harness for measuring it.
plugins {
    kotlin("multiplatform")
}

evaluationDependsOn(":engine-worker")

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName = "engine-worker-demo"
        browser()
        binaries.executable()
        // Same setting as :engine-worker, so that `?engine=page` and `?engine=worker`
        // compare the same engine.
        compilerOptions { freeCompilerArgs.add("-Xwasm-enable-array-range-checks=false") }
    }

    sourceSets {
        wasmJsMain.dependencies {
            implementation(project(":engine"))
        }
    }
}

// A static site: serve build/demo with any web server.
//   ./gradlew :engine-worker-demo:demoSite
//   python3 -m http.server -d engine-worker-demo/build/demo 8080
//   http://localhost:8080/?engine=worker   or   ?engine=page
//
// This is the only supported way to run the demo. The page (site/index.html) loads the
// compiler's .mjs output, the Worker and the weights, none of which the standard
// webpack distribution (wasmJsBrowserDistribution) contains.
val demoSite by tasks.registering(Sync::class) {
    description = "Assembles the demo page, the engine Worker and the weights into build/demo"
    group = "build"
    from(tasks.named("compileProductionExecutableKotlinWasmJsOptimize"))
    from(layout.projectDirectory.dir("site"))
    from(project(":engine-worker").tasks.named("engineWorkerDist")) { into("worker") }
    from(rootProject.tasks.named("compressWeights"))
    into(layout.buildDirectory.dir("demo"))
}
