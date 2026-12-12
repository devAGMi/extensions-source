package eu.kanade.tachiyomi.extension.es.aedex

import android.content.Context
import android.text.InputType
import android.util.Base64
import android.util.LruCache
import android.util.Log
import android.widget.Toast
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.multisrc.catharsis.Catharsis
import eu.kanade.tachiyomi.multisrc.catharsis.ChapterDto
import eu.kanade.tachiyomi.multisrc.catharsis.MangaDto
import eu.kanade.tachiyomi.multisrc.catharsis.ReaderPassDto
import eu.kanade.tachiyomi.multisrc.catharsis.ReaderPassRequest
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.asJsoup
import keiyoushi.utils.attrOrNull
import keiyoushi.utils.getPreferences
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Instant

@Source
abstract class Aedex :
    Catharsis(),
    ConfigurableSource {

    private val accountCookies get() = AccountCookies(client.cookieJar, baseUrl.toHttpUrl())
    private val sessionTokens = SessionTokenCache()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        fun sessionStatus(): String = if (accountCookies.hasSession()) {
            "Sesión cargada"
        } else {
            "Sin sesión"
        }

        val status = actionPreference(screen.context) { preference ->
            if (!accountCookies.hasSession()) {
                preference.summary = sessionStatus()
                Toast.makeText(screen.context, "No hay una sesión cargada.", Toast.LENGTH_SHORT).show()
            } else {
                preference.setEnabled(false)
                preference.summary = "Comprobando sesión..."
                CoroutineScope(Dispatchers.Main).launch {
                    try {
                        val valid = sessionAccessToken(force = true) != null
                        val message = when {
                            !accountCookies.hasSession() -> "Sin sesión"
                            valid -> "Sesión válida"
                            else -> "No se pudo confirmar la sesión"
                        }
                        preference.summary = message
                        Toast.makeText(screen.context, message, Toast.LENGTH_LONG).show()
                    } finally {
                        preference.setEnabled(true)
                    }
                }
            }
        }.apply {
            key = "aedex_session_status"
            title = "Estado de la sesión"
        }
        fun updateStatus() {
            status.summary = sessionStatus()
        }
        updateStatus()
        screen.addPreference(status)
        EditTextPreference(screen.context).apply {
            key = "aedex_import_session"
            title = "Importar cookies de mi sesión"
            summary = "Solo cookies de sesión de tu propia cuenta. No se guardan en esta preferencia."
            dialogTitle = "Importar sesión"
            dialogMessage = "Introduce las cookies de sesión de tu cuenta en formato nombre=valor. No compartas estos datos."
            setOnBindEditTextListener { edit ->
                edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                // Show an opaque placeholder, not the actual credential in a dialog draft.
                edit.setText(if (accountCookies.hasSession()) SESSION_PLACEHOLDER else "")
                edit.selectAll()
            }
            setOnPreferenceChangeListener { _, value ->
                val input = value as String
                if (input == SESSION_PLACEHOLDER && accountCookies.hasSession()) return@setOnPreferenceChangeListener false
                sessionTokens.invalidate()
                val imported = runCatching { accountCookies.importSession(input) }.getOrDefault(false)
                sessionTokens.invalidate()
                if (imported) {
                    sessions.evictAll()
                    signer = null
                }
                updateStatus()
                Toast.makeText(screen.context, if (imported) "Sesión importada. Abre un capítulo para comprobarla." else "No se pudo importar una cookie de sesión válida.", Toast.LENGTH_LONG).show()
                false
            }
        }.also(screen::addPreference)
        actionPreference(screen.context) {
            sessionTokens.invalidate()
            val cleared = runCatching { accountCookies.clearSession() }.getOrDefault(false)
            sessionTokens.invalidate()
            sessions.evictAll()
            signer = null
            updateStatus()
            Toast.makeText(screen.context, if (cleared) "Sesión local eliminada." else "No se pudo eliminar la sesión completa.", Toast.LENGTH_SHORT).show()
        }.apply {
            key = "aedex_clear_session"
            title = "Eliminar sesión local"
            summary = "Borra las cookies de autenticación de Aedex de esta aplicación."
        }.also(screen::addPreference)
    }

    // The extension API stub lacks Preference(Context), although AndroidX provides it.
    // Some hosts shrink that constructor, so keep a non-dialog fallback.
    private fun actionPreference(context: Context, action: (Preference) -> Unit): Preference {
        val plain = runCatching {
            Preference::class.java.getConstructor(Context::class.java).newInstance(context)
        }.getOrNull()
        if (plain != null) {
            return plain.apply {
                setOnPreferenceClickListener { preference ->
                    action(preference)
                    true
                }
            }
        }
        return CheckBoxPreference(context).apply {
            setDefaultValue(false)
            setOnPreferenceChangeListener { preference, _ ->
                action(preference)
                false
            }
        }
    }

    override val apiUrl get() = "$baseUrl/api/backend"

    override val apiHeaders get() = headersBuilder()
        .set("System", "aedex")
        .set("X-FK-Sistema", "1")
        .build()

    override suspend fun backendGet(url: HttpUrl, fetch: Fetch): Response {
        val origin = baseUrl.toHttpUrl()
        if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port ||
            !url.isHttps || !url.encodedPath.startsWith("/api/backend/")
        ) return super.backendGet(url, fetch)

        suspend fun send(token: String?): Response {
            val requestHeaders = apiHeaders.newBuilder()
                .apply { token?.let { set("Authorization", "Bearer $it") } }
                .build()
            Log.d(AUTH_TAG, "backend GET bearer=${token != null}")
            return client.get(url, requestHeaders, fetch, cacheControl = PRIVATE_REQUEST_CACHE, ensureSuccess = false)
        }

        val token = sessionAccessToken()
        if (token == null && accountCookies.hasSession()) throw IOException(SESSION_TOKEN_ERROR)
        var response = send(token)
        if (response.code == 401 && accountCookies.hasSession()) {
            val renewed = try {
                sessionAccessToken(force = true)
            } catch (error: Exception) {
                response.close()
                throw error
            }
            if (renewed != null) {
                response.close()
                response = send(renewed)
            }
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw HttpException(code)
        }
        return response
    }

    override val mangaPath = "comic"

    private val seriesWebIds by lazy {
        val preferences = getPreferences()
        SeriesWebIds(
            read = { preferences.getString(it, null) },
            write = { key, value -> preferences.edit().putString(key, value).apply() },
        )
    }

    // Keep the API slug as Mihon's stable identity; only public web routes use UUIDs.
    override fun mangaKey(manga: MangaDto): String {
        seriesWebIds.remember(manga.slug, manga.uuid)
        return manga.slug
    }

    override fun getMangaUrl(manga: SManga) = "$baseUrl/$mangaPath/${seriesWebIds.publicKey(manga.url) ?: manga.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || url.pathSegments.firstOrNull() != mangaPath) return null
        val key = url.pathSegments.getOrNull(1) ?: return null
        val slug = seriesWebIds.slugFor(key) ?: return super.getMangaByUrl(url)
        val apiUrl = "$baseUrl/$mangaPath/".toHttpUrl().newBuilder().addPathSegment(slug).build()
        return super.getMangaByUrl(apiUrl)
    }

    override fun OkHttpClient.Builder.addReaderInterceptors(): OkHttpClient.Builder = addInterceptor(ImageInterceptor(::renewSession))

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl/$mangaPath/${seriesWebIds.publicChapterPath(chapter.url)}"

    private suspend fun resolveChapterWebUrl(chapter: SChapter): String {
        val slug = chapter.url.substringBeforeLast('/')
        if (seriesWebIds.publicKey(slug) == null) {
            // Existing library entries may predate the UUID cache.
            val url = "$apiUrl/mangas".toHttpUrl().newBuilder().addPathSegment(slug).build()
            val dto = backendGet(url).parseAs<MangaDto>()
            if (dto.slug != slug) throw IOException("Aedex: la API devolvió una obra diferente.")
            seriesWebIds.remember(dto.slug, dto.uuid)
            if (seriesWebIds.publicKey(slug) == null) {
                throw IOException("Aedex: la API no devolvió un UUID válido para esta obra.")
            }
        }
        return getChapterUrl(chapter)
    }

    // fecha_publicacion has no offset; the site shows date_created
    override fun chapterDate(chapter: ChapterDto) = Instant.tryParse(chapter.dateCreated)

    // Signs the site's reader calls; its keys come with the chapter page
    @Volatile
    private var signer: ReaderSigner? = null

    // The reader pass is the site's `ax_rp` cookie, bound to the connection's IP
    override fun storedReaderPass(): ReaderPassDto? = client.cookieJar.loadForRequest("$baseUrl/lector/".toHttpUrl())
        .firstOrNull { it.name == PASS_COOKIE }
        ?.let { ReaderPassDto(it.value, it.expiresAt) }

    override suspend fun redeemReaderPass(capToken: String, sitekey: String, fetch: Fetch): ReaderPassDto {
        val signer = signer ?: throw IOException("Reader keys not found")
        val headers = headersBuilder().set(signer.buildName, signer.buildId).build()
        client.post(
            "$baseUrl/lector/pase",
            headers,
            fetch,
            ReaderPassRequest(capToken, sitekey).toJsonRequestBody(),
            ensureSuccess = false,
        ).use { response ->
            if (response.code == 409) throw OutdatedReaderException()
            if (!response.isSuccessful) throw response.siteError(response.apiError()?.code)
        }
        return storedReaderPass() ?: throw IOException("The site didn't hand out a reader pass")
    }

    // 409: the site rotated its reader keys, the chapter page has the new ones
    private class OutdatedReaderException : IOException("The site's reader changed, try again")

    private suspend fun requestFreeReader(chapter: SChapter, fetch: Fetch, freeReader: FreeReader): FreeReaderDto {
        // The reader endpoint now uses the same public series ID as the chapter URL.
        // Keep chapter.url (the original slug) unchanged for Mihon's library and API.
        val slug = seriesWebIds.publicKey(chapter.url.substringBeforeLast('/'))
            ?: throw IOException("Aedex: no se encontró el UUID de la obra.")
        // The site sends the number as parseFloat does
        val number = chapter.url.substringAfterLast('/').let { it.toDoubleOrNull()?.toString()?.removeSuffix(".0") ?: it }
        val body = FreeReaderRequest(slug, number, "gratis").toJsonRequestBody()
        var renewPass = false
        // Ask the site's normal session endpoint for the current account token.
        var accessToken = sessionAccessToken()
        if (accessToken == null && accountCookies.hasSession()) throw IOException(SESSION_TOKEN_ERROR)
        var refreshedToken = false
        for (attempt in 1..MAX_ATTEMPTS) {
            val retry = attempt < MAX_ATTEMPTS
            try {
                val readerSigner = signer ?: loadSigner(chapter).also { signer = it }
                readerPass(fetch, renewPass)
                val time = Clock.System.now().toEpochMilliseconds()
                val (proofName, proof) = readerSigner.proof("c", "$slug/$number", time)
                val headers = headersBuilder()
                    .set("X-Catharsis-Ws-Pub", freeReader.publicKey)
                    .set(readerSigner.buildName, readerSigner.buildId)
                    .set(proofName, proof)
                    .apply { accessToken?.let { set("Authorization", "Bearer $it") } }
                    .build()
                client.post("$baseUrl/lector/capitulo", headers, fetch, body, ensureSuccess = false).use { response ->
                    when {
                        response.isSuccessful -> return response.parseAs<FreeReaderDto>()
                        response.code == 409 && retry -> signer = null
                        else -> {
                            val code = response.apiError()?.code
                            when {
                                // The pass is gone, or was given to another IP: solve a new one
                                response.code == 403 && code == "READER_PASS_REQUIRED" && retry -> renewPass = true
                                code == "LOGIN_REQUIRED" && retry && !refreshedToken && accountCookies.hasSession() -> {
                                    refreshedToken = true
                                    accessToken = sessionAccessToken(force = true) ?: throw IOException(LOGIN_REQUIRED_MESSAGE)
                                }
                                code == "LOGIN_REQUIRED" -> throw IOException(LOGIN_REQUIRED_MESSAGE)
                                else -> throw response.siteError(code)
                            }
                        }
                    }
                }
            } catch (_: OutdatedReaderException) {
                if (!retry) throw OutdatedReaderException()
                signer = null
            }
        }
        throw IOException("Couldn't open the reader")
    }

    private suspend fun sessionAccessToken(force: Boolean = false): String? {
        val token = sessionTokens.get(
            force = force,
            fingerprint = { accountCookies.sessionFingerprint() },
            load = { loadSessionToken() },
        )
        Log.d(AUTH_TAG, "session result tokenPresent=${token != null} cookiePresent=${accountCookies.hasSession()}")
        return token
    }

    private suspend fun loadSessionToken(): LoadedSessionToken? = try {
        val origin = baseUrl.toHttpUrl()
        val requestCookies = accountCookies.sessionCookies()
        Log.d(AUTH_TAG, "session GET cookieCount=${requestCookies.size}")
        client.get("$baseUrl/api/auth/session", headersBuilder().build(), Fetch.XHR, cacheControl = PRIVATE_REQUEST_CACHE, ensureSuccess = false).use { response ->
            Log.d(AUTH_TAG, "session HTTP ${response.code}")
            val finalUrl = response.request.url
            if (!response.isSuccessful || finalUrl.scheme != origin.scheme || finalUrl.host != origin.host || finalUrl.port != origin.port ||
                finalUrl.encodedPath != "/api/auth/session"
            ) {
                Log.d(AUTH_TAG, "session response rejected: status or URL")
                null
            } else {
                val replacement = AccountCookies.replacementFingerprint(
                    requestCookies,
                    response.headers("Set-Cookie").mapNotNull { Cookie.parse(finalUrl, it) },
                    Clock.System.now().toEpochMilliseconds(),
                )
                val token = response.parseAs<AedexSessionDto>().token()
                    ?.takeIf { value -> value.all { it.code in 33..126 } }
                Log.d(AUTH_TAG, "session response tokenPresent=${token != null} replacementPresent=${replacement != null}")
                token?.let { LoadedSessionToken(it, replacement) }
            }
        }
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.d(AUTH_TAG, "session fetch failed: ${error.javaClass.simpleName}")
        null
    }

    private suspend fun loadSigner(chapter: SChapter): ReaderSigner {
        val doc = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        if (doc.title().startsWith("Not found", ignoreCase = true) ||
            doc.selectFirst("template[data-dgst='NEXT_HTTP_ERROR_FALLBACK;404']") != null
        ) {
            throw IOException("Aedex: capítulo no encontrado o no disponible en la web.")
        }
        doc.selectFirst("[data-t][data-s]")?.let { vault ->
            return ReaderSigner("ax", vault.attr("data-t"), vault.attr("data-s"))
        }
        val hexAttrs = doc.select("[hidden]").firstNotNullOfOrNull { el ->
            el.attributes()
                .filter { it.key.startsWith("data-") && HEX_32_REGEX.matches(it.value) }
                .takeIf { it.size == 2 }
        } ?: throw IOException("Reader keys not found")
        return ReaderSigner("ax", hexAttrs[0].value, hexAttrs[1].value)
    }

    private suspend fun openReader(chapter: SChapter): Document {
        val chapterWebUrl = resolveChapterWebUrl(chapter)
        val fetch = Fetch.XHR.from("$chapterWebUrl?modo=gratis")
        val freeReader = FreeReader()
        val free = requestFreeReader(chapter, fetch, freeReader)
        // WebSockets stay on OkHttp: Cronet can't upgrade a connection
        val wsHeaders = headersBuilder().set("Origin", baseUrl).build()
        val ready = freeReader.countdown(network.client, wsHeaders, free.wsUrl, free.wsTicket)
        return client.post(
            ready.redirectUrl!!,
            Fetch.DOCUMENT.from(chapterWebUrl),
            FormBody.Builder().add("data", ready.redirectData!!).build(),
        ).asJsoup()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val session = readerSession(openReader(chapter))
        sessions.put(chapter.url, session)
        return List(session.pageCount) { index ->
            Page(index, url = session.readerUrl, imageUrl = session.imageUrl(index, chapter.url))
        }
    }

    private fun readerSession(reader: Document): ReaderSession {
        // Same lookups as the site's own reader script
        val seed = reader.selectFirst("meta[name=reader-token]")?.attr("content")
            ?: reader.getElementById("bv-frame")?.attr("data-seed")
            ?: throw IOException("Reader seed not found")
        val lector = reader.select("script").firstNotNullOfOrNull { LECTOR_REGEX.find(it.data())?.groupValues?.get(1) }
            ?.let { Base64.decode(it, Base64.DEFAULT).decodeToString().parseAs<LectorDto>() }
            ?: throw IOException("Reader keys not found")
        val handles = lector.pages.ifEmpty {
            reader.select("canvas.manga-page-canvas").mapNotNull { it.attrOrNull("data-cid") ?: it.attrOrNull("data-h") }
        }.ifEmpty { throw IOException("Reader pages not found") }
        return ReaderSession(
            readerUrl = reader.location(),
            keys = VisitKeys(lector.token, seed, lector.liveKey, lector.now - Clock.System.now().toEpochMilliseconds(), lector.xorByte?.takeIf { it in 1..255 } ?: 0x43),
            handles = handles,
        )
    }

    private val sessions = LruCache<String, ReaderSession>(10)
    private val sessionLock = Mutex()

    // The page list Mihon caches can hold the keys of a visit the site forgot:
    // a new visit replaces it, unless another page request already made one
    private fun renewSession(chapterKey: String, staleSeed: String): ReaderSession? = runBlocking {
        sessionLock.withLock {
            sessions[chapterKey]?.takeIf { it.keys.seed != staleSeed }
                ?: readerSession(openReader(SChapter.create().apply { url = chapterKey })).also { sessions.put(chapterKey, it) }
        }
    }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .fetch(Fetch.XHR.from(page.url))
        .build()

    companion object {
        private const val AUTH_TAG = "AedexAuth"
        private const val SESSION_TOKEN_ERROR = "No se pudo obtener el token de la sesión. Comprueba Estado de la sesión en Ajustes de Aedex."
        private val PRIVATE_REQUEST_CACHE = CacheControl.Builder().noCache().noStore().build()
        private const val SESSION_PLACEHOLDER = "••••••••••••••••••••••••"
        private const val PASS_COOKIE = "ax_rp"
        private const val MAX_ATTEMPTS = 3
        private val HEX_32_REGEX = Regex("^[0-9a-f]{32}$")
        private val LECTOR_REGEX = Regex("""window\.(?:readerContext|__BV_CTX__)\s*=\s*JSON\.parse\(atob\("([^"]+)"\)\)""")
    }
}

internal const val LOGIN_REQUIRED_MESSAGE = "Se requiere una sesión válida de Aedex. Revisa Ajustes de Aedex."
