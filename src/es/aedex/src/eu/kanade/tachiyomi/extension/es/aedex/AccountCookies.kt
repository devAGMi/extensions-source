package eu.kanade.tachiyomi.extension.es.aedex

import android.webkit.CookieManager
import keiyoushi.utils.sha256
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

// Only account-session cookies are accepted, never unrelated reader passes or challenge cookies.
internal class AccountCookies(private val jar: CookieJar, private val origin: HttpUrl) {
    private val sessionUrl = origin.newBuilder().encodedPath("/api/auth/session").query(null).fragment(null).build()

    private val cookiePaths = listOf("/", "/api", "/api/", "/api/auth", "/api/auth/", "/api/auth/session", "/lector", "/lector/")
    private fun current() = (listOf(sessionUrl) + cookiePaths.map { origin.newBuilder().encodedPath(it).build() })
        .flatMap { jar.loadForRequest(it) }
        .filter { isSessionName(it.name) }
        .distinctBy { it.name to it.value }

    fun hasSession(): Boolean = current().isNotEmpty()

    // Detect account changes even when the session is updated outside the preference screen.
    fun sessionCookies(): List<Cookie> = jar.loadForRequest(sessionUrl).filter { isSessionName(it.name) }

    fun sessionFingerprint(): String? = fingerprint(sessionCookies())

    fun importSession(input: String): Boolean {
        if (!origin.isHttps || input.length > 65536 || input.any { it == '\r' || it == '\n' || it.code < 32 || it.code == 127 }) return false
        val cookies = linkedMapOf<String, Cookie>()
        for (part in input.trim().removePrefix("Cookie:").split(';')) {
            val pair = part.trim()
            val name = pair.substringBefore('=').trim()
            if (!isSessionName(name) || '=' !in pair) continue
            val value = pair.substringAfter('=').trim()
            if (value.isEmpty() || value.any { it.code !in 33..126 || it == ';' }) return false
            val cookie = Cookie.parse(sessionUrl, "$name=$value; Path=/; Secure; HttpOnly") ?: return false
            if (cookie.name != name || cookie.value != value || cookies.put(name, cookie) != null) return false
        }
        if (cookies.isEmpty()) return false
        if (!clearSession()) return false
        jar.saveFromResponse(sessionUrl, cookies.values.toList())
        CookieManager.getInstance().flush()
        val saved = current().associateBy { it.name }
        return cookies.all { (name, cookie) -> saved[name]?.value == cookie.value }
    }

    fun clearSession(): Boolean {
        val names = current().map { it.name }.distinct()
        if (names.isEmpty()) return true
        val manager = CookieManager.getInstance()
        // AndroidCookieJar reparses CookieManager.getCookie(), losing original Path/Domain.
        // Expire only the recognized account cookies, at the root and known account paths.
        for (name in names) {
            for (path in cookiePaths) {
                val url = origin.newBuilder().encodedPath(path).query(null).fragment(null).build().toString()
                val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path; Secure; HttpOnly"
                manager.setCookie(url, expired)
                manager.setCookie(url, "$expired; Domain=${origin.host}")
            }
        }
        manager.flush()
        return !hasSession()
    }

    companion object {
        private val SESSION_NAME = Regex("^(?:__Secure-)?(?:next-auth|authjs)\\.session-token(?:\\.[0-9]+)?$")

        internal fun isSessionName(name: String): Boolean = SESSION_NAME.matches(name)

        // NextAuth may rotate only some chunks of a session cookie.
        internal fun replacementFingerprint(before: List<Cookie>, updates: List<Cookie>, now: Long): String? {
            val changes = updates.filter { isSessionName(it.name) }
            if (changes.isEmpty()) return null
            val merged = before.associateBy { it.name }.toMutableMap()
            for (cookie in changes) {
                if (cookie.expiresAt <= now || cookie.value.isEmpty()) merged.remove(cookie.name)
                else merged[cookie.name] = cookie
            }
            return fingerprint(merged.values.toList())
        }

        internal fun fingerprint(cookies: List<Cookie>): String? = cookies
            .filter { isSessionName(it.name) }
            .map { "${it.name}=${it.value}" }
            .sorted()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(";")
            ?.sha256()?.toHexString()
    }
}
