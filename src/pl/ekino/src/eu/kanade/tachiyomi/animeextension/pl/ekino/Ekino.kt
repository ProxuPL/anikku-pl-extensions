package eu.kanade.tachiyomi.animeextension.pl.ekino

import androidx.preference.EditTextPreference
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
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.OkHttpClient

/**
 * Ekino.ws — polski serwis z filmami i serialami online (bez logowania do przeglądania).
 *
 * Wyszukiwanie to POST /search/qf z polem `q`. Strumienie pochodzą z zakładek odtwarzaczy
 * ShowPlayer('<host>','<id>') -> /watch/f/<host>/<id>, które przekierowują do hostera
 * (upzone.cc albo play.ekino.link -> mfw09.org). Serial ma odcinki /serie/watch/<slug>+season[N]+episode[M]+.
 */
@Source
abstract class Ekino :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 3)

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Jakość"),
        QualityFilter(),
        AnimeFilter.Header("Gatunek"),
        GenreFilter(),
    )

    private fun genreTerm(filters: AnimeFilterList): String? = filters.firstInstanceOrNull<GenreFilter>()?.state?.let { GENRE_VALUES.getOrNull(it) }?.takeIf { it != "Wszystkie" }

    private class QualityFilter : AnimeFilter.Select<String>("Jakość", QUALITY_VALUES, 0)
    private class GenreFilter : AnimeFilter.Select<String>("Gatunek", GENRE_VALUES, 0)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val home = client.get("$baseUrl/", CacheControl.FORCE_NETWORK).use { it.body.string() }
        val popular = runCatching {
            client.get("$baseUrl/popularne", CacheControl.FORCE_NETWORK).use { it.body.string() }
        }.getOrNull()
        return AnimesPage(parseCards(home) + parseCards(popular.orEmpty()), hasNextPage = false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val term = listOf(query, genreTerm(filters)).filter { !it.isNullOrBlank() }.joinToString(" ")
        val html = client.post(
            "$baseUrl/search/qf",
            FormBody.Builder().add("q", term).build(),
        ).use { it.body.string() }
        return AnimesPage(parseCards(html), hasNextPage = false)
    }

    private fun parseCards(html: String): List<SAnime> = jsoup(html, baseUrl)
        .select("""a[href^='/movie/show']""")
        .mapNotNull { a ->
            val href = a.attr("abs:href").ifBlank { baseUrl + a.attr("href") }
            if (href.isBlank()) return@mapNotNull null
            SAnime.create().apply {
                url = href
                title = a.attr("title").ifBlank { a.selectFirst("img")?.attr("alt").orEmpty() }
                thumbnail_url = a.selectFirst("img")?.let { img ->
                    img.attr("abs:src").takeIf { it.isNotBlank() }
                        ?: img.attr("data-src").takeIf { it.isNotBlank() }?.let { baseUrl + it }
                }
            }
        }
        .distinctBy { it.url }

    // ============================== Details ===============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val html = client.get(anime.url, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val doc = jsoup(html, baseUrl)
        val details = if (fetchDetails) {
            SAnime.create().apply {
                url = anime.url
                title = doc.selectFirst("h1.title")?.text()?.trim()
                    ?: doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
                thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
                    ?.takeIf { it.startsWith("http") }
                    ?: THUMB_REGEX.find(html)?.let { baseUrl + it.value }
                description = doc.selectFirst("meta[name=description]")?.attr("content")
            }
        } else {
            anime
        }
        val newEpisodes = if (fetchEpisodes) {
            if (anime.url.contains("/serie/")) parseSeriesEpisodes(doc) else listOf(movieEpisode(anime.url))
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

    private fun parseSeriesEpisodes(doc: org.jsoup.nodes.Document): List<SEpisode> = doc.select("""a[href^='/serie/watch']""").mapNotNull { a ->
        val href = a.attr("abs:href").ifBlank { baseUrl + a.attr("href") }
        if (href.isBlank()) return@mapNotNull null
        val season = SEASON_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull() ?: 1f
        val number = EPISODE_REGEX.find(href)?.groupValues?.get(1)?.toFloatOrNull() ?: 1f
        SEpisode.create().apply {
            name = "S$season ".plus(a.text().trim().ifBlank { "Odcinek $number" })
            episode_number = number
            this.url = href
        }
    }.distinctBy { it.url }

    // ============================== Hosters ===============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val html = client.get(episode.url, CacheControl.FORCE_NETWORK).use { it.body.string() }
        return SHOW_PLAYER_REGEX.findAll(html).mapNotNull { match ->
            val host = match.groupValues[1]
            val id = match.groupValues[2]
            if (host.isBlank() || id.isBlank()) return@mapNotNull null
            Hoster(
                hosterUrl = "$baseUrl/watch/f/$host/$id",
                hosterName = host,
                internalData = host,
            )
        }.toList().distinctBy { it.hosterUrl }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val html = client.get(hoster.hosterUrl, CacheControl.FORCE_NETWORK).use { it.body.string() }
        // upzone exposes the real player via a.buttonprch; the "player" host redirects to play.ekino.link -> mfw09.
        val target = BUTTONPRCH_REGEX.find(html)?.groupValues?.get(1)
            ?: PLAY_LINK_REGEX.find(html)?.groupValues?.get(1)
        val list = when {
            target != null && target.contains("mfw09.org/e/") -> extractMfw09(target)
            target != null && target.contains("upzone.cc") -> extractUpzone(target)
            target != null -> genericVideos(target)
            else -> genericVideos(hoster.hosterUrl, html)
        }
        if (list.isNotEmpty()) return list
        // Hostery za Turnstile/SPA nie oddaja strumienia clientowi; gdy jest resolver, pytamy go.
        val resolver = preferences.getString(PREF_RESOLVER, DEFAULT_RESOLVER)!!.trim()
        val targetUrl = target ?: hoster.hosterUrl
        if (resolver.isNotBlank()) {
            val body = runCatching {
                client.get(resolver.replace("%s", targetUrl.encodeQueryParam()), CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.body.string() }
            }.getOrNull().orEmpty()
            val url = VIDEO_REGEX.find(body)?.value ?: VIDEO_JSON_REGEX.find(body)?.groupValues?.get(1)
            if (url != null) return listOf(video(url, targetUrl))
        }
        return list
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_RESOLVER
                title = "Resolver URL"
                summary = "Szablon z %s na URL embeda; zwraca JSON/tekst ze strumieniem. Używany gdy hoster blokuje clienty."
            },
        )
    }

    /** mfw09 is a Vite SPA; the video url comes from a JSON api, with a page scan as fallback. */
    private suspend fun extractMfw09(embedUrl: String): List<Video> {
        val code = embedUrl.substringAfterLast('/')
        for (path in listOf("api/$code", "api/embed/$code", "api/play/$code", "api/video/$code")) {
            val body = runCatching {
                client.get("https://mfw09.org/$path", CacheControl.FORCE_NETWORK, ensureSuccess = false).use { it.body.string() }
            }.getOrNull()
            val url = VIDEO_JSON_REGEX.find(body.orEmpty())?.groupValues?.get(1)
            if (url != null) return listOf(video(url, embedUrl))
        }
        return genericVideos(embedUrl)
    }

    /** upzone embeds either expose a direct file/stream url or are premium-gated. */
    private suspend fun extractUpzone(embedUrl: String): List<Video> {
        val html = client.get(embedUrl, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val direct = VIDEO_REGEX.find(html)?.value
        if (direct != null) return listOf(video(direct, embedUrl))
        return genericVideos(embedUrl, html)
    }

    // Hoster odsyła 403/404 strumieniowi bez nagłówków przeglądarki, więc idą one w Video.
    private fun video(url: String, referer: String) = Video(
        videoUrl = url,
        videoTitle = "Strumień",
        headers = headers.newBuilder().set("User-Agent", BROWSER_UA).set("Referer", referer).build(),
    )

    private suspend fun genericVideos(url: String, html: String? = null): List<Video> {
        val body = html ?: client.get(url, CacheControl.FORCE_NETWORK).use { it.body.string() }
        return VIDEO_REGEX.findAll(body).map { video(it.value, url) }.toList()
    }

    companion object {
        private const val PREF_RESOLVER = "ekino_resolver"
        private const val DEFAULT_RESOLVER = "https://resolver-liart.vercel.app/api/resolve?url=%s"
        private const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
        private val SHOW_PLAYER_REGEX = Regex("""ShowPlayer\('([^']+)','([^']+)'\)""")
        private val BUTTONPRCH_REGEX = Regex("""class="buttonprch"[^>]*href="([^"]+)"""")
        private val PLAY_LINK_REGEX = Regex("""(https://play\.ekino\.link/[^"'\s<>]+)""")
        private val SEASON_REGEX = Regex("""season\[(\d+)\]""")
        private val EPISODE_REGEX = Regex("""episode\[(\d+)\]""")
        private val VIDEO_REGEX = Regex("""https?://[^"'\s<>\\]+?\.(?:m3u8|mp4)[^"'\s<>\\]*""")
        private val VIDEO_JSON_REGEX = Regex(""""(?:url|src|source|file)"\s*:\s*"(https?://[^"]+)"""")
        private val THUMB_REGEX = Regex("""/static/thumb/[A-Za-z0-9]+\.jpg""")

        private val QUALITY_VALUES = arrayOf("Wszystkie", "HD", "4K")
        private val GENRE_VALUES = arrayOf("Wszystkie", "Akcja", "Komedia", "Dramat", "Animacja", "Kryminał", "Dokumentalny", "Sci-Fi", "Thriller", "Horror")
    }
}

private fun jsoup(html: String, base: String) = org.jsoup.Jsoup.parse(html, base)

private fun String.encodeQueryParam() = java.net.URLEncoder.encode(this, "UTF-8")
