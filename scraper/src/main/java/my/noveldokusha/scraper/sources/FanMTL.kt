package my.noveldokusha.scraper.sources

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.postPayload
import my.noveldokusha.network.postRequest
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toUrlBuilderSafe
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Novel main page (chapter list) example:
 * https://www.fanmtl.com/novel/information.html
 * Chapter url example:
 * https://www.fanmtl.com/novel/information_1.html
 */
class FanMTL(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "fanmtl"
    override val nameStrId = R.string.source_name_fanmtl
    override val baseUrl = "https://www.fanmtl.com/"
    override val catalogUrl = "https://www.fanmtl.com/list/all/all-onclick-0.html"
    override val language = LanguageCode.ENGLISH

    @Volatile
    private var lastSearchQuery: String? = null

    @Volatile
    private var lastSearchId: String? = null

    private fun extractCover(element: Element): String {
        val img = element.selectFirst("img") ?: return ""
        val dataSrc = img.attr("abs:data-src")
        if (dataSrc.isNotBlank() && !dataSrc.contains("placeholder")) return dataSrc
        val src = img.attr("abs:src")
        if (src.isNotBlank() && !src.contains("placeholder")) return src
        return ""
    }

    override suspend fun getChapterTitle(doc: Document): String?
        = withContext(Dispatchers.Default) {
            (doc.selectFirst(".chapter-title") ?: doc.selectFirst("h1"))?.text()?.trim()
        }

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        doc.selectFirst("#chapter-article .chapter-content")?.let {
            it.select("script").remove()
            it.select("div[align=\"center\"]").remove()
            it.select(".ads").remove()
            TextExtractor.get(it)
        } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val img = doc.selectFirst(".novel-header figure.cover img")
            val dataSrc = img?.attr("abs:data-src")?.takeIf { it.isNotBlank() && !it.contains("placeholder") }
            dataSrc ?: img?.attr("abs:src")?.takeIf { it.isNotBlank() && !it.contains("placeholder") }
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            networkClient.get(bookUrl).toDocument()
                .selectFirst(".novel-info .description, .novel-synopsis, .summary .content")
                ?.let { TextExtractor.get(it) }
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val chapters = mutableListOf<ChapterResult>()

            val firstDoc = networkClient.get(bookUrl).toDocument()
            val lastPageLink = firstDoc.select(".pagination a[data-ajax-update]").lastOrNull()

            if (lastPageLink != null) {
                val lastPageUrl = lastPageLink.attr("href")
                val pageMatch = Regex("page=(\\d+)").find(lastPageUrl)
                val wjmMatch = Regex("wjm=([^&]+)").find(lastPageUrl)

                if (pageMatch != null && wjmMatch != null) {
                    val pageCount = pageMatch.groupValues[1].toInt() + 1
                    val wjm = wjmMatch.groupValues[1]

                    for (page in 0 until pageCount) {
                        val pageUrl = "${baseUrl}e/extend/fy.php?page=$page&wjm=$wjm"
                        val doc = networkClient.get(pageUrl).toDocument()

                        doc.select("ul.chapter-list li a[href]").forEach {
                            val title = it.selectFirst(".chapter-title")?.text() ?: it.text()
                            chapters.add(
                                ChapterResult(
                                    title = title.trim(),
                                    url = it.attr("abs:href")
                                )
                            )
                        }
                    }
                }
            } else {
                firstDoc.select("ul.chapter-list li a[href]").forEach {
                    val title = it.selectFirst(".chapter-title")?.text() ?: it.text()
                    chapters.add(
                        ChapterResult(
                            title = title.trim(),
                            url = it.attr("abs:href")
                        )
                    )
                }
            }

            chapters
        }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect("index=$index") {
            val url = "${baseUrl}list/all/all-onclick-$index.html"

            val doc = networkClient.get(url).toDocument()
            val books = doc.select(".novel-list .novel-item").mapNotNull {
                val link = it.selectFirst("a[href]") ?: return@mapNotNull null
                val title = it.selectFirst(".novel-title")?.text()
                    ?: link.attr("title").ifBlank { link.text() }

                BookResult(
                    title = title,
                    url = link.attr("abs:href"),
                    coverImageUrl = extractCover(it)
                )
            }

            val hasNext = doc.selectFirst(".pagination a[href*='onclick-${index + 1}.html']") != null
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
            if (input.isBlank())
                return@tryConnect PagedList.createEmpty(index = index)

            val doc = if (index == 0 || lastSearchQuery != input || lastSearchId.isNullOrBlank()) {
                val searchPost = postRequest("${baseUrl}e/search/index.php")
                    .postPayload {
                        add("keyboard", input)
                        add("show", "title")
                        add("tempid", "1")
                        add("tbname", "news")
                    }
                val response = networkClient.call(searchPost, followRedirects = true)
                val parsed = response.toDocument()
                val searchId = Uri.parse(parsed.location()).getQueryParameter("searchid")
                    ?: parsed.selectFirst(".pagination a[href*='searchid=']")?.attr("href")
                        ?.let { Regex("searchid=(\\d+)").find(it)?.groupValues?.get(1) }
                lastSearchQuery = input
                lastSearchId = searchId
                if (index > 0 && !searchId.isNullOrBlank()) {
                    val pageUrl = "${baseUrl}e/search/result/index.php".toUrlBuilderSafe()
                        .add("page", index)
                        .add("searchid", searchId)
                        .toString()
                    networkClient.get(pageUrl).toDocument()
                } else {
                    parsed
                }
            } else {
                val searchId = lastSearchId!!
                val pageUrl = "${baseUrl}e/search/result/index.php".toUrlBuilderSafe()
                    .add("page", index)
                    .add("searchid", searchId)
                    .toString()
                networkClient.get(pageUrl).toDocument()
            }

            val books = doc.select(".novel-list .novel-item").mapNotNull {
                val link = it.selectFirst("a[href]") ?: return@mapNotNull null
                val title = it.selectFirst(".novel-title")?.text()
                    ?: link.attr("title").ifBlank { link.text() }

                BookResult(
                    title = title,
                    url = link.attr("abs:href"),
                    coverImageUrl = extractCover(it)
                )
            }

            val hasNext = doc.selectFirst(".pagination a[href*='page=${index + 1}']") != null
            PagedList(
                list = books,
                index = index,
                isLastPage = books.isEmpty() || !hasNext
            )
        }
    }
}
