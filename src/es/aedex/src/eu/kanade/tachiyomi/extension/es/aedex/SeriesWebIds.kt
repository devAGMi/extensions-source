package eu.kanade.tachiyomi.extension.es.aedex

/**
 * Only public URLs use the UUID. The original manga and chapter keys remain unchanged.
 * The backing store contains public identifiers, not session data.
 */
internal class SeriesWebIds(
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
) {
    fun remember(slug: String, uuid: String?) {
        if (slug.isBlank() || uuid == null || !UUID_REGEX.matches(uuid)) return
        val forward = "aedex_web_uuid_$slug"
        val reverse = "aedex_web_slug_$uuid"
        if (read(forward) != uuid) write(forward, uuid)
        if (read(reverse) != slug) write(reverse, slug)
    }

    fun publicKey(key: String): String? = key.takeIf(UUID_REGEX::matches)
        ?: read("aedex_web_uuid_$key")?.takeIf(UUID_REGEX::matches)

    fun slugFor(key: String): String? = key.takeIf(UUID_REGEX::matches)
        ?.let { read("aedex_web_slug_$it") }

    fun publicChapterPath(chapterKey: String): String {
        val slug = chapterKey.substringBeforeLast('/')
        val number = chapterKey.substringAfterLast('/')
        return "${publicKey(slug) ?: slug}/$number"
    }

    companion object {
        private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
