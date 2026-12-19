package eu.kanade.tachiyomi.animeextension.pl.filman

import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.util.Base64

/**
 * Filman.cc — polski serwis z filmami i serialami online.
 *
 * Cała strona jest za logowaniem; formularz logowania używa reCAPTCHA, ale serwer pomija ją
 * dla user-agentów konsoli/TV (np. "Android TV"), dlatego logowanie wykonywane jest z takim UA.
 * Sesja (ciasteczka) jest przenoszona jawnie nagłówkiem Cookie, żeby nie zależeć od memory cookie
 * klienta. Strumienie: tabela linków -> /link/token -> embed.tmp-url.pro -> (XOR) -> hoster.
 */
@Source
abstract class Filman :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 3)

    // The login form skips reCAPTCHA for console/TV user agents.
    private val loginHeaders: Headers
        get() = headers.newBuilder()
            .set("User-Agent", "Kodi/20.0 (Android TV)")
            .build()

    @Volatile
    private var loggedIn = false

    @Volatile
    private var sessionCookie: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun withSession(hdrs: Headers): Headers = sessionCookie?.let { hdrs.newBuilder().set("Cookie", it).build() } ?: hdrs

    // Sesja filman jest wiązana z user-agentem logowania, więc wszystkie zapytania idą z tym samym UA.
    private suspend fun getHtml(url: String, hdrs: Headers = loginHeaders): String = client.get(url, withSession(hdrs), CacheControl.FORCE_NETWORK).use { it.body.string() }

    private suspend fun ensureLoggedIn() {
        if (loggedIn) return
        if (sessionCookie == null) {
            sessionCookie = preferences.getString(PREF_COOKIE, null)
            if (sessionCookie != null) {
                loggedIn = true
                return
            }
        }
        val probe = client.get("$baseUrl/online", loginHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        val html = probe.use { it.body.string() }
        val redirectedToLogin = probe.request.url.encodedPath.contains("logowanie")
        if (redirectedToLogin || html.contains("signin-form")) {
            val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1).orEmpty()
            val login = preferences.getString(PREF_LOGIN, "")!!.trim()
            val password = preferences.getString(PREF_PASSWORD, "")!!.trim()
            if (login.isNotBlank() && password.isNotBlank()) {
                val resp = client.post(
                    "$baseUrl/logowanie",
                    loginHeaders,
                    FormBody.Builder()
                        .add("_csrf", csrf)
                        .add("login", login)
                        .add("password", password)
                        .add("remember", "on")
                        .add("submit", "")
                        .build(),
                )
                val cookies = resp.headers("Set-Cookie").joinToString("; ") { it.substringBefore(";") }
                if (cookies.isNotBlank()) {
                    sessionCookie = cookies
                    preferences.edit().putString(PREF_COOKIE, cookies).apply()
                }
                resp.close()
            }
        }
        loggedIn = true
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = listPage("$baseUrl/filmy/", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = listPage("$baseUrl/online", page)

    private suspend fun listPage(url: String, page: Int): AnimesPage {
        ensureLoggedIn()
        val target = if (page > 1) "$url" + (if (url.endsWith("/")) "page/$page/" else "/page/$page") else url
        val html = getHtml(target)
        return AnimesPage(parsePosters(html), hasNextPage = html.contains("next"))
    }

    // =============================== Search ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Gatunek"),
        GenreFilter(),
        AnimeFilter.Header("Jakość"),
        QualityFilter(),
    )

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        ensureLoggedIn()
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.state?.let { GENRE_VALUES.getOrNull(it) }?.takeIf { it != "Wszystkie" }
        val quality = filters.firstInstanceOrNull<QualityFilter>()?.state?.let { QUALITY_VALUES.getOrNull(it) }?.takeIf { it != "Wszystkie" }
        val term = listOf(query, genre, quality).filter { !it.isNullOrBlank() }.joinToString(" ")
        val html = getHtml("$baseUrl/search?phrase=${term.encodeQueryParam()}")
        return AnimesPage(parsePosters(html), hasNextPage = false)
    }

    private class GenreFilter : AnimeFilter.Select<String>("Gatunek", GENRE_VALUES, 0)
    private class QualityFilter : AnimeFilter.Select<String>("Jakość", QUALITY_VALUES, 0)

    private fun parsePosters(html: String): List<SAnime> = jsoup(html, baseUrl)
        .select("div.poster")
        .mapNotNull { poster ->
            val anchor = poster.selectFirst("a[href]") ?: return@mapNotNull null
            val href = anchor.attr("abs:href").ifBlank { anchor.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            val posterUrl = poster.selectFirst("img")?.let { img ->
                img.attr("abs:src").takeIf { it.isNotBlank() }
                    ?: img.attr("src").takeIf { it.startsWith("http") }
                    ?: img.attr("src").takeIf { it.startsWith("/") }?.let { baseUrl + it }
                    ?: img.attr("data-src").takeIf { it.isNotBlank() }?.let { baseUrl + it }
            } ?: poster.selectFirst("picture source")?.attr("srcset")?.substringBefore(' ')
                ?.let { if (it.startsWith("http")) it else baseUrl + it }
            val year = poster.parent()?.getElementsByClass("film_year")?.firstOrNull()?.text()?.trim()?.takeIf { it.isNotEmpty() }
            SAnime.create().apply {
                url = href
                title = anchor.attr("title").ifBlank { poster.parent()?.getElementsByClass("film_title")?.firstOrNull()?.text().orEmpty() }
                thumbnail_url = posterUrl
                description = poster.parent()?.getElementsByClass("film_year")?.firstOrNull()?.text()
                if (year != null) description = "Rok: $year"
            }
        }

    // ============================== Details ===============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        ensureLoggedIn()
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val html = getHtml(anime.url)
        val doc = jsoup(html, baseUrl)
        val details = if (fetchDetails) {
            SAnime.create().apply {
                url = anime.url
                title = doc.selectFirst("meta[property=og:title]")?.attr("content")
                    ?.substringBefore(" - Filman")
                    ?: doc.selectFirst("h1")?.text().orEmpty()
                thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
                description = doc.selectFirst("meta[name=description]")?.attr("content")
                genre = doc.select("a[href*='/filmy/genre']").joinToString(", ") { it.text() }.takeIf { it.isNotBlank() }
            }
        } else {
            anime
        }
        val newEpisodes = if (fetchEpisodes) {
            if (anime.url.contains("/s/")) parseEpisodes(doc) else listOf(movieEpisode(anime.url))
        } else {
            episodes
        }
        return SAnimeUpdate(details, newEpisodes)
    }

    private fun movieEpisode(url: String) = SEpisode.create().apply {
        name = "Film"
        episode_number = 1f
        this.url = url
    }

    private fun parseEpisodes(doc: org.jsoup.nodes.Document): List<SEpisode> {
        val list = doc.selectFirst("#episode-list") ?: return emptyList()
        val result = mutableListOf<SEpisode>()
        list.select("> li").forEach { seasonLi ->
            val season = seasonLi.selectFirst("> span")?.text()?.trim().orEmpty()
            seasonLi.select("> ul > li > a[href]").forEachIndexed { index, a ->
                val label = a.text().trim()
                val number = EP_NUM_REGEX.find(label)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: (index + 1).toFloat()
                result += SEpisode.create().apply {
                    name = if (season.isBlank()) label else "$season - $label"
                    episode_number = number
                    url = a.attr("abs:href").ifBlank { a.attr("href") }
                }
            }
        }
        return result
    }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        ensureLoggedIn()
        val html = getHtml(episode.url)
        val doc = jsoup(html, baseUrl)
        val routeToken = ROUTE_TOKEN_REGEX.find(html)?.groupValues?.get(1).orEmpty()
        return doc.select("#links tbody tr.version").mapNotNull { row ->
            val anchor = row.selectFirst("td.link-to-video a[data-id]") ?: return@mapNotNull null
            val linkId = anchor.attr("data-id")
            if (linkId.isBlank() || linkId == "0") return@mapNotNull null
            val hosting = anchor.selectFirst("img")?.attr("alt")?.trim().orEmpty().ifBlank { anchor.text().trim() }
            val version = row.selectFirst("td:nth-child(2)")?.text()?.trim().orEmpty()
            val quality = row.selectFirst("td:nth-child(3)")?.text()?.trim().orEmpty()
            val name = buildString {
                append(hosting.ifBlank { "Player" })
                if (version.isNotBlank()) append(" · $version")
                if (quality.isNotBlank()) append(" · $quality")
            }
            Hoster(
                hosterUrl = linkId,
                hosterName = name,
                internalData = HosterData(linkId, routeToken).toJsonString(),
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        val tokenJson = client.get(
            "$baseUrl/link/token?link_id=${data.linkId}&rt=${data.rt}",
            withSession(loginHeaders.newBuilder().set("X-Requested-With", "XMLHttpRequest").build()),
            CacheControl.FORCE_NETWORK,
        ).use { it.body.string() }
        val embedUrl = TOKEN_URL_REGEX.find(tokenJson)?.groupValues?.get(1)
            ?.let { runCatching { String(Base64.getDecoder().decode(it)) }.getOrNull() }
            ?: return emptyList()
        val resolved = resolveHoster(embedUrl)
        if (resolved.isNotEmpty()) return resolved
        // Hostery za Cloudflare nie oddaja prostego URL; gdy ustawiono resolver, pytasz go o strumien.
        val resolver = preferences.getString(PREF_RESOLVER, DEFAULT_RESOLVER)!!.trim()
        if (resolver.isNotBlank()) {
            val target = decodeHoster(embedUrl) ?: embedUrl
            val body = runCatching {
                client.get(resolver.replace("%s", target.encodeQueryParam()), CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.body.string() }
            }.getOrNull().orEmpty()
            val url = VIDEO_REGEX.find(body)?.value ?: TOKEN_URL_REGEX.find(body)?.groupValues?.get(1)
            // Hoster odsyła 403/404 strumieniowi bez nagłówków przeglądarki, więc idą one w Video.
            if (url != null) {
                return listOf(Video(videoUrl = url, videoTitle = "Resolver", headers = headers.newBuilder().set("User-Agent", BROWSER_UA).set("Referer", target).build()))
            }
        }
        // Bez strumienia nie oddajemy embeda (player zwraca "unrecognized file format"); lepiej pusta lista.
        return emptyList()
    }

    private suspend fun decodeHoster(embedUrl: String): String? {
        val embedHtml = runCatching { getHtml(embedUrl) }.getOrNull() ?: return null
        val enc = XOR_E_REGEX.find(embedHtml)?.groupValues?.get(1) ?: return null
        val key = listOfNotNull(
            XOR_A_REGEX.find(embedHtml)?.groupValues?.get(1),
            XOR_B_REGEX.find(embedHtml)?.groupValues?.get(1),
            XOR_C_REGEX.find(embedHtml)?.groupValues?.get(1),
        ).joinToString("")
        return if (key.isNotEmpty()) xorDecode(enc, key) else null
    }

    private suspend fun resolveHoster(embedUrl: String): List<Video> {
        val hosterUrl = decodeHoster(embedUrl)
        return when {
            hosterUrl != null && hosterUrl.contains("streamtape.com/e/") -> streamtapeVideos(hosterUrl)
            hosterUrl != null && hosterUrl.contains("bysezoxexe.com/e/") -> byseVideos(hosterUrl)
            hosterUrl != null -> genericVideos(hosterUrl)
            else -> genericVideos(embedUrl)
        }
    }

    /** bysezoxexe to SPA; plik przychodzi z /api/videos/stream/<kod> (Cloudflare czasem 403 dla clientów bez przeglądarki). */
    private suspend fun byseVideos(embed: String): List<Video> {
        val code = embed.substringAfterLast('/')
        val browser = headers.newBuilder()
            .set("User-Agent", BROWSER_UA)
            .set("Accept", "*/*")
            .set("Origin", "https://bysezoxexe.com")
            .set("Referer", embed)
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "same-origin")
            .build()
        val body = runCatching {
            client.get("https://bysezoxexe.com/api/videos/stream/$code", browser, CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.body.string() }
        }.getOrNull().orEmpty()
        val url = TOKEN_URL_REGEX.find(body)?.groupValues?.get(1) ?: VIDEO_REGEX.find(body)?.value
        return if (url != null) {
            listOf(Video(videoUrl = url, videoTitle = "Stream", headers = browser))
        } else {
            genericVideos(embed)
        }
    }

    private suspend fun streamtapeVideos(url: String): List<Video> {
        val html = getHtml(url)
        val path = STREAMTAPE_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val videoUrl = "https://streamtape.com$path"
        return listOf(
            Video(
                videoUrl = videoUrl,
                videoTitle = "Streamtape",
                headers = headers.newBuilder().set("Referer", url).build(),
            ),
        )
    }

    private suspend fun genericVideos(url: String): List<Video> {
        val html = getHtml(url)
        return VIDEO_REGEX.findAll(html).map { match ->
            Video(
                videoUrl = match.value,
                videoTitle = "Strumień",
                headers = headers.newBuilder().set("Referer", url).build(),
            )
        }.toList()
    }

    private fun xorDecode(encoded: String, key: String): String {
        val raw = Base64.getDecoder().decode(encoded)
        val out = StringBuilder(raw.size)
        for (i in raw.indices) {
            out.append((raw[i].toInt() xor key[i % key.length].code).toChar())
        }
        return out.toString()
    }

    // ============================ Preferences =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_RESOLVER
                title = "Resolver URL"
                summary = "Szablon z %s na URL embeda; zwraca JSON/tekst ze strumieniem. Używany gdy hoster blokuje clienty."
            },
        )
        screen.addPreference(
            Preference(screen.context).apply {
                key = PREF_LOGIN_BTN
                title = "Zaloguj ponownie"
                summary = "Wymusza ponowne logowanie. reCAPTCHA jest omijana user-agentem konsoli/TV."
                setOnPreferenceClickListener {
                    loggedIn = false
                    sessionCookie = null
                    preferences.edit().remove(PREF_COOKIE).apply()
                    scope.launch { runCatching { ensureLoggedIn() } }
                    true
                }
            },
        )
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_LOGIN
                title = "Nazwa użytkownika Filman"
                summary = "%s"
            },
        )
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_PASSWORD
                title = "Hasło Filman"
                summary = "%s"
            },
        )
    }

    @Serializable
    private class HosterData(val linkId: String, val rt: String)

    companion object {
        private const val PREF_LOGIN = "filman_login"
        private const val PREF_PASSWORD = "filman_password"
        private const val PREF_LOGIN_BTN = "filman_login_btn"
        private const val PREF_COOKIE = "filman_cookie"
        private const val PREF_RESOLVER = "filman_resolver"
        private const val DEFAULT_RESOLVER = "https://resolver-liart.vercel.app/api/resolve?url=%s"

        private val GENRE_VALUES = arrayOf("Wszystkie", "Akcja", "Komedia", "Dramat", "Animacja", "Kryminał", "Dokumentalny", "Sci-Fi", "Thriller", "Horror", "Familijny")
        private val QUALITY_VALUES = arrayOf("Wszystkie", "HD", "4K")

        private const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
        private val CSRF_REGEX = Regex("""name="_csrf" value="([^"]+)"""")
        private val ROUTE_TOKEN_REGEX = Regex("""routeToken = '([^']+)'""")
        private val TOKEN_URL_REGEX = Regex(""""url":"([^"]+)"""")
        private val EP_NUM_REGEX = Regex("""\[s\d+e(\d+(?:\.\d+)?)\]""")
        private val XOR_E_REGEX = Regex("""var _e\s*=\s*'([^']+)'""")
        private val XOR_A_REGEX = Regex("""var _a\s*=\s*'([^']+)'""")
        private val XOR_B_REGEX = Regex("""var _b\s*=\s*'([^']+)'""")
        private val XOR_C_REGEX = Regex("""var _c\s*=\s*'([^']+)'""")
        private val STREAMTAPE_REGEX = Regex("""id="(?:ideoolink|robotlink)"[^>]*>(/streamtape\.com/get_video[^<]+)<""")
        private val VIDEO_REGEX = Regex("""https?://[^"'\s<>]+?\.(?:m3u8|mp4)""")

        private fun String.encodeQueryParam() = java.net.URLEncoder.encode(this, "UTF-8")
    }
}

private fun jsoup(html: String, base: String) = org.jsoup.Jsoup.parse(html, base)
