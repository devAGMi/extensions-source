package eu.kanade.tachiyomi.extension.es.aedex

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

// Only account-session cookies are accepted, never unrelated reader passes or challenge cookies.
internal class AccountCookies(private val jar: CookieJar, private val origin: HttpUrl) {
    private val sessionUrl = origin.newBuilder().encodedPath("/api/auth/session").query(null).fragment(null).build()

    private fun current() = jar.loadForRequest(sessionUrl).filter { isSessionName(it.name) }

    fun hasSession(): Boolean = current().isNotEmpty()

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
        clearSession()
        jar.saveFromResponse(sessionUrl, cookies.values.toList())
        val saved = current().associateBy { it.name }
        return cookies.all { (name, cookie) -> saved[name]?.value == cookie.value }
    }

    fun clearSession() {
        val expired = current().map { cookie ->
            Cookie.Builder()
                .name(cookie.name)
                .value("")
                .apply { if (cookie.hostOnly) hostOnlyDomain(cookie.domain) else domain(cookie.domain) }
                .path(cookie.path)
                .secure()
                .httpOnly()
                .expiresAt(0)
                .build()
        }
        if (expired.isNotEmpty()) jar.saveFromResponse(sessionUrl, expired)
    }

    companion object {
        private val SESSION_NAME = Regex("^(?:__Secure-)?(?:next-auth|authjs)\\.session-token(?:\\.[0-9]+)?$")

        internal fun isSessionName(name: String): Boolean = SESSION_NAME.matches(name)
    }
}
