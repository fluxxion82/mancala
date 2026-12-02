@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.engine.ml

import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Asks the runtime to call back from a new task, then suspends until it does. The
 * callback only queues the resumption on the coroutine dispatcher, which may take one
 * more task; by then the event loop has turned at least once. A cancel ends the wait at
 * once, and the callback that comes later finds the continuation already finished and
 * does nothing.
 */
internal actual suspend fun returnToEventLoop(strategy: YieldStrategy) {
    suspendCancellableCoroutine { continuation ->
        val resume = { continuation.resume(Unit) }
        when (strategy) {
            YieldStrategy.Timeout -> callFromTimeout(resume)
            YieldStrategy.Channel -> callFromChannel(resume)
            YieldStrategy.Scheduler -> callFromSchedulerYield(resume)
            YieldStrategy.Legacy -> error("the legacy strategy yields to the dispatcher only")
        }
    }
}

@JsFun("(callback) => { setTimeout(callback, 0); }")
private external fun callFromTimeout(callback: () -> Unit)

// A new channel each time, closed once used, so that an idle port never keeps Node alive.
@JsFun(
    """
    (callback) => {
        const channel = new MessageChannel();
        channel.port1.onmessage = () => { channel.port1.close(); callback(); };
        channel.port2.postMessage(null);
    }
    """,
)
private external fun callFromChannel(callback: () -> Unit)

@JsFun(
    """
    (callback) => {
        if (globalThis.scheduler && typeof globalThis.scheduler.yield === 'function') {
            globalThis.scheduler.yield().then(callback);
        } else {
            const channel = new MessageChannel();
            channel.port1.onmessage = () => { channel.port1.close(); callback(); };
            channel.port2.postMessage(null);
        }
    }
    """,
)
private external fun callFromSchedulerYield(callback: () -> Unit)
