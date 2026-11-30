package my.noveldokusha.scraper.sources

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toJson
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.nodes.Document

/**
 * Novel main page (chapter list) example:
 * https://lnmtl.com/novel/against-the-gods
 * Chapter url example:
 * https://lnmtl.com/chapter/against-the-gods-book-21-chapter-2203
 */
class LNMTL(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "lnmtl"
    override val nameStrId = R.string.source_name_lnmtl
    override val baseUrl = "https://lnmtl.com/"
    override val catalogUrl = "https://lnmtl.com/novel"
    override val language = LanguageCode.ENGLISH

    override suspend fun getChapterTitle(doc: Document): String? =
        (doc.selectFirst(".chapter-title") ?: doc.selectFirst("h1"))?.text()?.trim()

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        doc.selectFirst(".chapter-body, .reading-content")?.let { element ->
            element.select("script, .ads, .ad, .original, sentence.original").remove()
            TextExtractor.get(element)
        } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            doc.selectFirst(".novel-cover img, .media-left img[src^='http']")?.attr("abs:src")
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            doc.selectFirst(".description, .summary")?.let { TextExtractor.get(it) }
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val html = doc.html()
            val chapters = mutableListOf<ChapterResult>()

            val volumesMatch = Regex("""lnmtl\.volumes\s*=\s*(\[.*?]);""").find(html)
            if (volumesMatch != null) {
                val volumes = JsonParser.parseString(volumesMatch.groupValues[1]).asJsonArray
                for (volEl in volumes) {
                    val volObj = volEl.asJsonObject
                    val volId = volObj.get("id")?.asInt ?: continue
                    var page = 1
                    while (true) {
                        val apiUrl = "${baseUrl}chapter?page=$page&volumeId=$volId"
                        val respJson = networkClient.get(apiUrl).toJson().asJsonObject
                        val data = respJson.getAsJsonArray("data") ?: break
                        for (chEl in data) {
                            val ch = chEl.asJsonObject
                            val slug = ch.get("slug")?.takeIf { !it.isJsonNull }?.asString ?: continue
                            val num = ch.get("number")?.takeIf { !it.isJsonNull }?.asString ?: ""
                            val title = ch.get("title")?.takeIf { !it.isJsonNull }?.asString ?: ""
                            val fullTitle = if (num.isNotBlank() && title.isNotBlank()) "Ch. $num: $title"
                            else if (num.isNotBlank()) "Ch. $num"
                            else title
                            chapters.add(
                                ChapterResult(
                                    title = fullTitle.trim(),
                                    url = "${baseUrl}chapter/$slug"
                                )
                            )
                        }
                        val currentPage = respJson.get("current_page")?.asInt ?: page
                        val lastPage = respJson.get("last_page")?.asInt ?: currentPage
                        if (currentPage >= lastPage || data.size() == 0) break
                        page++
                    }
                }
            }

            if (chapters.isNotEmpty()) return@tryConnect chapters.distinctBy { it.url }

            doc.select(".chapter-list a, .chapters a, a[href*='/chapter/']").map {
                ChapterResult(
                    title = it.text(),
                    url = it.attr("abs:href")
                )
            }.distinctBy { it.url }
        }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val page = index + 1
            val url = "${baseUrl}novel?page=$page"

            val doc = networkClient.get(url).toDocument()
            val books = doc.select(".novel-item, .media").mapNotNull {
                val link = it.selectFirst(".media-title a")
                    ?: it.selectFirst(".novel-name a")
                    ?: it.selectFirst("a[href*='/novel/']")
                    ?: return@mapNotNull null
                val title = link.text().trim()
                if (title.isBlank()) return@mapNotNull null
                val bookCover = it.selectFirst("img")?.attr("abs:src") ?: ""

                BookResult(
                    title = title,
                    url = link.attr("abs:href"),
                    coverImageUrl = bookCover
                )
            }

            val hasNext = doc.selectFirst(".pagination a[rel=next], .pagination li:not(.disabled) a[href*='page=${page + 1}']") != null
            PagedList(
                list = books,
                index = index,
                isLastPage = books.isEmpty() || !hasNext
            )
        }
    }

    override suspend fun getCatalogSearch(
        index: Int,
        input: String
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            if (input.isBlank() || index > 0)
                return@tryConnect PagedList.createEmpty(index = index)

            val catalogHtml = networkClient.get(catalogUrl).toDocument().html()
            val prefetchPath = Regex("""prefetch:\s*['"]([^'"]*novels[^'"]*\.json)['"]""")
                .find(catalogHtml)?.groupValues?.get(1)
                ?: "/build/storage/novels-942e52eede.json"
            val jsonUrl = if (prefetchPath.startsWith("http")) prefetchPath
            else baseUrl.trimEnd('/') + (if (prefetchPath.startsWith("/")) "" else "/") + prefetchPath

            val novelsArray = networkClient.get(jsonUrl).toJson().asJsonArray
            val terms = input.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }

            val books = novelsArray.mapNotNull { el ->
                val obj = el.asJsonObject
                val name = obj.get("name")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
                val alt = obj.get("name_alternative")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val spelling = obj.get("name_spelling_clean")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val acronym = obj.get("name_acronym")?.takeIf { !it.isJsonNull }?.asString ?: ""
                val haystack = "$name $alt $spelling $acronym".lowercase()

                if (!terms.all { haystack.contains(it) }) return@mapNotNull null

                val url = obj.get("url")?.takeIf { !it.isJsonNull }?.asString
                    ?: "${baseUrl}novel/${obj.get("slug")?.asString ?: return@mapNotNull null}"
                val image = obj.get("image")?.takeIf { !it.isJsonNull }?.asString ?: ""

                BookResult(
                    title = name,
                    url = url,
                    coverImageUrl = image
                )
            }

            PagedList(
                list = books,
                index = index,
                isLastPage = true
            )
        }
    }
}