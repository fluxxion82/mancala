package ai.sterling.engine.ml

import kotlinx.coroutines.yield

// A JVM search has a thread of its own; there is no event loop to give back.
internal actual suspend fun returnToEventLoop(strategy: YieldStrategy) = yield()
