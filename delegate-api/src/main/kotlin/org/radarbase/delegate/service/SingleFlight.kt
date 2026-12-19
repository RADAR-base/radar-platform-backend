package org.radarbase.delegate.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.concurrent.ConcurrentHashMap

/**
 * One load per key at a time: concurrent callers share the in-flight result or failure (R73). The load runs in its
 * own scope, so a caller giving up at its request deadline neither cancels it for the others nor waits for it.
 */
class SingleFlight<V> {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<V>>()

    suspend fun get(
        key: String,
        load: suspend () -> V,
    ): V {
        val flight =
            inFlight.computeIfAbsent(key) {
                // Removed when it completes, even if every caller has given up by then: never reused afterwards.
                scope.async(start = CoroutineStart.LAZY) { load() }.also { d -> d.invokeOnCompletion { inFlight.remove(key, d) } }
            }
        flight.start()
        return flight.await()
    }
}
