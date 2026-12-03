package eu.kanade.tachiyomi.extension.es.aedex

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

// Memory only. A cookie change or explicit invalidation prevents reusing another account's token.
internal class SessionTokenCache(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val mutex = Mutex()
    private val generation = AtomicLong()
    @Volatile
    private var cached: Entry? = null

    fun invalidate() {
        generation.incrementAndGet()
        cached = null
    }

    suspend fun get(force: Boolean, fingerprint: () -> String?, load: suspend () -> String?): String? = mutex.withLock {
        val epoch = generation.get()
        val before = fingerprint()
        if (before == null) {
            cached = null
            return@withLock null
        }
        if (!force) {
            cached?.takeIf { it.generation == epoch && it.fingerprint == before && it.expiresAt > now() }
                ?.let { return@withLock it.token }
        }
        cached = null
        val token = load() ?: return@withLock null
        val after = fingerprint()
        if (generation.get() != epoch || after == null || after != before) return@withLock null
        cached = Entry(token, after, now() + TTL, epoch)
        token
    }

    private data class Entry(val token: String, val fingerprint: String, val expiresAt: Long, val generation: Long)

    private companion object {
        const val TTL = 30_000L
    }
}
