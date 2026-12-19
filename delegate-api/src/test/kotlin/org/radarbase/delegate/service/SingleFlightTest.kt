package org.radarbase.delegate.service

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

class SingleFlightTest {
    /**
     * e2e (fix round 1): every caller gave up at its deadline before a failing load finished; the failed load stayed
     * in flight for good and every later request was an instant 503, even once Hydra was back.
     */
    @Test
    fun a_load_finished_after_all_callers_left_is_not_reused() {
        val flights = SingleFlight<String>()
        val loads = AtomicInteger()
        runBlocking {
            val gaveUp =
                withTimeoutOrNull(50) {
                    flights.get("k") {
                        loads.incrementAndGet()
                        delay(200)
                        error("down")
                    }
                }
            assertEquals(null, gaveUp)
            delay(400)
            assertEquals("up", flights.get("k") { "up".also { loads.incrementAndGet() } })
        }
        assertEquals(2, loads.get())
    }

    @Test
    fun concurrent_callers_share_one_load_and_its_failure() {
        val flights = SingleFlight<String>()
        val loads = AtomicInteger()
        runBlocking {
            val load: suspend () -> String = {
                loads.incrementAndGet()
                delay(100)
                error("down")
            }
            val a = async { runCatching { flights.get("k", load) } }
            val b = async { runCatching { flights.get("k", load) } }
            assertThrows<IllegalStateException> { a.await().getOrThrow() }
            assertThrows<IllegalStateException> { b.await().getOrThrow() }
        }
        assertEquals(1, loads.get())
    }
}
