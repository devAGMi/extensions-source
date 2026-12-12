package eu.kanade.tachiyomi.extension.es.aedex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SeriesWebIdsTest {
    private val store = mutableMapOf<String, String>()
    private fun ids() = SeriesWebIds(store::get) { key, value -> store[key] = value }

    @Test
    fun publicRoutesKeepOriginalChapterKey() {
        val slug = "sample-series"
        val uuid = "ed14785c-263b-4e61-b7a5-c9b441770019"
        val chapter = "$slug/126"
        val resolver = ids()
        assertNull(resolver.publicKey(slug))
        assertEquals(chapter, resolver.publicChapterPath(chapter))
        resolver.remember(slug, uuid)
        assertEquals(uuid, ids().publicKey(slug))
        assertEquals("$uuid/126", ids().publicChapterPath(chapter))
        assertEquals("$uuid/12.5", ids().publicChapterPath("$slug/12.5"))
        assertEquals(slug, ids().slugFor(uuid))
        assertEquals("$slug/126", chapter)
    }

    @Test
    fun ignoresMissingAndMalformedUuids() {
        val resolver = ids()
        resolver.remember("sample-series", "../other")
        assertNull(resolver.publicKey("sample-series"))
        val uuid = "ed14785c-263b-4e61-b7a5-c9b441770019"
        resolver.remember("sample-series", uuid)
        resolver.remember("sample-series", null)
        assertEquals(uuid, resolver.publicKey("sample-series"))
        assertEquals(uuid, resolver.publicKey(uuid))
    }
}
