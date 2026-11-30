package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.addPath
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toJson
import my.noveldokusha.network.toUrlBuilderSafe
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult

/**
 * Novel main page (chapter list) example:
 * https://lightnovelstranslations.com/the-sage-summoned-to-another-world/
 * Chapter url example:
 * https://lightnovelstranslations.com/the-sage-summoned-to-another-world/the-sage-summoned-to-another-world-volume-1-chapter-1/
 */
class LightNovelsTranslations(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "light_novel_translations"
    override val nameStrId = R.string.source_name_light_novel_translations
    override val baseUrl = "https://lightnovelstranslations.com/"
    override val catalogUrl = "https://lightnovelstranslations.com/browse/?sortby=highest-rated"
    override val iconUrl =
        "https://c10.patreonusercontent.com/4/patreon-media/p/campaign/458169/797a2e9b03094435947635c4da0fc683/eyJ3IjoyMDB9/1.jpeg?token-time=2145916800&token-hash=2gkkI3EgQqRPh5dQe9uxrULjURfQVm60BHKUdh91MtE%3D"
    override val language = LanguageCode.ENGLISH

    override suspend fun getChapterTitle(doc: org.jsoup.nodes.Document): String? =
        withContext(Dispatchers.Default) {
            doc.selectFirst(".text_story h2, h2.chapter-title, .chapter-title, h1.entry-title, .entry-title")?.text()?.trim()
        }

    override suspend fun getChapterText(doc: org.jsoup.nodes.Document): String =
        withContext(Dispatchers.Default) {
            doc.selectFirst(".text_story, .entry-content, .reading-content, .text-left, .chapter-content")?.let { element ->
                element.select("script, style, ins, .ads, h2:first-child").remove()
                TextExtractor.get(element).trim()
            } ?: ""
        }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val img = networkClient.get(bookUrl)
                .toDocument()
                .selectFirst(".novel-image img[src]:not(.lnt-current-placeholder)")
                ?: return@tryConnect null
            val raw = img.absUrl("src").ifBlank { img.attr("src") }
            if (raw.isBlank() || raw.contains("lnt-banner-wordmark")) return@tryConnect null
            raw.toUrlBuilderSafe()
                .clearQuery()
                .toString()
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String,
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            networkClient.get(bookUrl).toDocument()
                .selectFirst(".novel_text")
                ?.let {
                    it.select(".alternate_titles").remove()
                    TextExtractor.get(it).trim()
                }
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val url = bookUrl.toUrlBuilderSafe()
                .add("tab", "table_contents")

            val firstDoc = networkClient.get(url).toDocument()

            fun extractChapters(doc: org.jsoup.nodes.Document): List<ChapterResult> =
                doc.select(".chapter-item a[href]")
                    .mapNotNull { el ->
                        val href = el.absUrl("href").ifBlank { el.attr("href") }
                        if (href.isBlank() || href.contains("tab=table_contents")) return@mapNotNull null
                        val title = el.text().trim()
                        if (title.isBlank()) return@mapNotNull null
                        ChapterResult(title = title, url = href)
                    }

            val volumeLinks = firstDoc.select("a.lnt-volume-link[href]")
            if (volumeLinks.isEmpty()) {
                return@tryConnect extractChapters(firstDoc).distinctBy { it.url }
            }

            val allDocs = volumeLinks.map { volLink ->
                val volUrl = volLink.absUrl("href").ifBlank { volLink.attr("href") }
                if (volLink.attr("aria-expanded") == "true" || volUrl.isBlank()) {
                    async { firstDoc }
                } else {
                    async { networkClient.get(volUrl).toDocument() }
                }
            }.awaitAll()

            allDocs.flatMap { extractChapters(it) }.distinctBy { it.url }
        }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val page = index + 1

            val url = "https://lightnovelstranslations.com".toUrlBuilderSafe().apply {
                addPath("browse")
                if (page > 1) {
                    addPath("page", page.toString())
                }
                add("sortby", "highest-rated")
            }

            val doc = networkClient.get(url).toDocument()
            doc
                .select(".read_list-story-item")
                .mapNotNull {
                    val titleElement = it.selectFirst(".wrap_item_content h3 a[href], .read_list-story-item--title a[href]")
                        ?: return@mapNotNull null

                    val img = it.selectFirst(".item_thumb img[src]")
                    val cover = img?.let { el ->
                        val s = el.absUrl("src").ifBlank { el.attr("src") }
                        if (el.hasClass("lnt-current-placeholder") || s.contains("lnt-banner-wordmark")) "" else s
                    } ?: ""

                    BookResult(
                        title = titleElement.text().trim(),
                        url = titleElement.absUrl("href").ifBlank { titleElement.attr("href") },
                        coverImageUrl = cover,
                        description = it.selectFirst(".lnt-b-description, .read_list-story-item--short_description")
                            ?.text() ?: ""
                    )
                }
                .let {
                    PagedList(
                        list = it,
                        index = index,
                        isLastPage = it.isEmpty() || doc.selectFirst(".next.page-numbers") == null
                    )
                }
        }
    }

    override suspend fun getCatalogSearch(
        index: Int,
        input: String
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            if (input.isBlank() || index > 0)
                return@tryConnect PagedList.createEmpty(index = index)

            val url = "https://lightnovelstranslations.com/wp-admin/admin-ajax.php"
                .toUrlBuilderSafe()
                .apply {
                    add("action", "search_novel_header")
                    add("search_key", input)
                }

            val json = networkClient.get(url).toJson()
            val array = if (json.isJsonArray) json.asJsonArray else return@tryConnect PagedList.createEmpty(index = index)
            array
                .mapNotNull { el ->
                    if (!el.isJsonArray) return@mapNotNull null
                    val arr = el.asJsonArray
                    if (arr.size() < 4) return@mapNotNull null
                    val rawCover = arr[3]
                    val cover = if (rawCover.isJsonPrimitive && rawCover.asJsonPrimitive.isString) {
                        rawCover.asString.takeIf { it.startsWith("http") } ?: ""
                    } else ""
                    BookResult(
                        title = arr[1].asString,
                        url = arr[2].asString,
                        coverImageUrl = cover
                    )
                }.let {
                    PagedList(
                        list = it,
                        index = index,
                        isLastPage = true
                    )
                }
        }
    }
}