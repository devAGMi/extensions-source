package eu.kanade.tachiyomi.extension.es.aedex

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionTokenCacheTest {
    @Test
    fun expiresAndRefreshes() = runBlocking {
        var clock = 0L
        var calls = 0
        val cache = SessionTokenCache { clock }
        suspend fun get(force: Boolean = false) = cache.get(force, { "synthetic-session" }) { LoadedSessionToken("token-${++calls}") }
        assertEquals("token-1", get())
        assertEquals("token-1", get())
        clock = 30_000
        assertEquals("token-2", get())
        assertEquals("token-3", get(true))
    }

    @Test
    fun accountChangesAndLogout() = runBlocking {
        var account: String? = "account-a"
        var calls = 0
        val cache = SessionTokenCache()
        suspend fun get() = cache.get(false, { account }) { LoadedSessionToken("token-${++calls}") }
        assertEquals("token-1", get())
        account = "account-b"
        assertEquals("token-2", get())
        cache.invalidate()
        assertEquals("token-3", get())
        account = null
        assertNull(get())
        assertEquals(3, calls)
    }

    @Test
    fun invalidationDuringFetchDiscardsToken() = runBlocking {
        val cache = SessionTokenCache()
        assertNull(cache.get(false, { "account" }) {
            cache.invalidate()
            LoadedSessionToken("old-token")
        })
        assertEquals("new-token", cache.get(false, { "account" }) { LoadedSessionToken("new-token") })
    }

    @Test
    fun acceptsServerCookieRotationButRejectsUnrelatedChange() = runBlocking {
        var account = "before"
        val cache = SessionTokenCache()
        assertEquals("rotated", cache.get(false, { account }) {
            account = "after"
            LoadedSessionToken("rotated", "after")
        })
        assertEquals("rotated", cache.get(false, { account }) { error("unexpected load") })
        var calls = 0
        assertEquals("new-token", cache.get(true, { account }) {
            if (++calls == 1) {
                account = "different-account"
                LoadedSessionToken("old-token", "unrelated-cookie")
            } else {
                LoadedSessionToken("new-token")
            }
        })
        assertEquals(2, calls)
    }

    @Test
    fun failureDoesNotReuseOldToken() = runBlocking {
        val cache = SessionTokenCache()
        assertEquals("token", cache.get(false, { "account" }) { LoadedSessionToken("token") })
        assertNull(cache.get(true, { "account" }) { null })
        assertEquals("fresh", cache.get(false, { "account" }) { LoadedSessionToken("fresh") })
    }
}
