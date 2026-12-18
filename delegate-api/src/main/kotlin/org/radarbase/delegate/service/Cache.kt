package org.radarbase.delegate.service

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Data cache with one lock per key: a slow fetch for one project never holds up another project's reads (R73).
 * Callers of the same key wait for the one fetch and share its result.
 */
class Cache<T>(
    private val expirySeconds: Long = 10L,
) {
    private val logger = LoggerFactory.getLogger(Cache::class.java)
    private val cache = ConcurrentHashMap<String, CacheEntry<T>>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private data class CacheEntry<T>(
        val data: T,
        val timestamp: Instant = Instant.now(),
    ) {
        fun isExpired(expirySeconds: Long): Boolean = Instant.now().isAfter(timestamp.plusSeconds(expirySeconds))
    }

    suspend fun withCache(
        cacheKey: String,
        fetchData: suspend () -> T,
        logMessage: String? = null,
    ): T {
        fresh(cacheKey)?.let { return it }
        return locks.computeIfAbsent(cacheKey) { Mutex() }.withLock {
            fresh(cacheKey)?.let {
                logMessage?.let { msg -> logger.debug(msg) }
                return@withLock it
            }
            fetchData().also { cache[cacheKey] = CacheEntry(it) }
        }
    }

    private fun fresh(cacheKey: String): T? = cache[cacheKey]?.takeUnless { it.isExpired(expirySeconds) }?.data

    fun clearCache(cacheKey: String) {
        cache.remove(cacheKey)
    }

    fun clearAllCache() {
        cache.clear()
    }
}
