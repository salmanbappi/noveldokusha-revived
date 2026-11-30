package my.noveldokusha.scraper.sources

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.getRequest
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toUrlBuilderSafe
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import okhttp3.Headers
import org.jsoup.Jsoup
import org.jsoup.nodes.Document


class FreeWebNovel(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "freewebnovel"
    override val nameStrId = R.string.source_name_freewebnovel
    override val baseUrl = "https://freewebnovel.com"
    override val catalogUrl = "https://freewebnovel.com/sort/latest-release"
    override val iconUrl = "https://freewebnovel.com/favicon.ico"
    override val language = LanguageCode.ENGLISH

    override suspend fun getChapterTitle(doc: Document): String? =
        withContext(Dispatchers.Default) {
            (doc.selectFirst("span.chapter")
                ?: doc.selectFirst(".chapter-title")
                ?: doc.selectFirst("h1"))?.text()?.trim()
        }

    override suspend fun getChapterText(doc: Document): String =
        withContext(Dispatchers.Default) {
            doc.selectFirst(".txt")?.let { element ->
                element.select("script").remove()
                element.select(".ads").remove()
                element.select("h4").remove()
                element.select("sub").remove()
                TextExtractor.get(element)
            } ?: ""
        }

    override suspend fun getBookCoverImageUrl(bookUrl: String): Response<String?> =
        withContext(Dispatchers.Default) {
            tryConnect {
                val img = networkClient.get(bookUrl)
                    .toDocument()
                    .selectFirst(".pic img")
                img?.attr("abs:data-src")?.ifEmpty { img.attr("abs:src") }?.takeIf { it.isNotBlank() }
            }
        }

    override suspend fun getBookDescription(bookUrl: String): Response<String?> =
        withContext(Dispatchers.Default) {
            tryConnect {
                networkClient.get(bookUrl)
                    .toDocument()
                    .selectFirst(".m-desc .txt")
                    ?.let { TextExtractor.get(it) }
            }
        }


    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val cleanUrl = bookUrl.substringBefore("?")
            val firstDoc = networkClient.get(cleanUrl).toDocument()

            fun extractLinks(root: org.jsoup.nodes.Element): List<ChapterResult> =
                root.select("li a, a[href]").mapNotNull { element ->
                    val title = element.attr("title").ifEmpty { element.text().trim() }
                    val href = element.attr("href")
                    if (href.isBlank()) return@mapNotNull null
                    val url = if (href.startsWith("http")) href else if (href.startsWith("/")) baseUrl + href else "$baseUrl/$href"
                    ChapterResult(title = title, url = url)
                }

            val totalPage = firstDoc.selectFirst("#indexListPage")
                ?.attr("data-total-page")?.toIntOrNull() ?: 1
            val totalChapters = firstDoc.selectFirst("#indexListPage")
                ?.attr("data-total-chapters")?.toIntOrNull() ?: 0

            if (totalPage > 1 || totalChapters > 40) {
                try {
                    val ajaxHeaders = Headers.Builder()
                        .add("X-Requested-With", "XMLHttpRequest")
                        .add("Referer", cleanUrl)
                        .build()

                    suspend fun fetchAjaxPage(page: Int): Pair<Int, List<ChapterResult>> {
                        val url = cleanUrl.toUrlBuilderSafe()
                            .add("ajax", "chapters")
                            .add("page", page)
                            .add("pageSize", 200)
                            .toString()
                        val raw = networkClient.call(getRequest(url, headers = ajaxHeaders)).use {
                            it.body?.string() ?: ""
                        }
                        if (!raw.trimStart().startsWith("{")) return 1 to emptyList()
                        val json = JsonParser.parseString(raw).asJsonObject
                        val tp = json.get("totalPage")?.takeIf { !it.isJsonNull }?.asInt ?: 1
                        val html = json.get("html")?.takeIf { !it.isJsonNull }?.asString ?: ""
                        val list = if (html.isNotBlank()) extractLinks(Jsoup.parseBodyFragment(html, baseUrl)) else emptyList()
                        return tp to list
                    }

                    val (pages200, page1List) = fetchAjaxPage(1)
                    if (page1List.isNotEmpty()) {
                        val allChapters = page1List.toMutableList()
                        for (p in 2..pages200) {
                            delay(250)
                            var pageChapters = runCatching { fetchAjaxPage(p).second }.getOrDefault(emptyList())
                            if (pageChapters.isEmpty()) {
                                delay(600)
                                pageChapters = runCatching { fetchAjaxPage(p).second }.getOrDefault(emptyList())
                            }
                            allChapters.addAll(pageChapters)
                        }
                        if (allChapters.isNotEmpty()) return@tryConnect allChapters.distinctBy { it.url }
                    }
                } catch (_: Exception) {
                    // Fall back to direct HTML parsing
                }
            }

            val idData = firstDoc.selectFirst("#idData")
            if (idData != null) {
                val list = extractLinks(idData)
                if (list.isNotEmpty()) return@tryConnect list.distinctBy { it.url }
            }

            firstDoc.select(".ul-list5 li a").mapNotNull { element ->
                val title = element.attr("title").ifEmpty { element.text().trim() }
                val href = element.attr("href")
                if (href.isBlank()) return@mapNotNull null
                val url = if (href.startsWith("http")) href else if (href.startsWith("/")) baseUrl + href else "$baseUrl/$href"
                ChapterResult(title = title, url = url)
            }.reversed().distinctBy { it.url }
        }
    }

    override suspend fun getCatalogList(index: Int): Response<PagedList<BookResult>> =
        withContext(Dispatchers.Default) {
            tryConnect("index=$index") {
                val page = index + 1
                val url = if (page == 1) "$baseUrl/sort/latest-release" else "$baseUrl/sort/latest-release/$page"

                val doc = networkClient.get(url).toDocument()
                val books = doc.select(".ul-list1 .li-row")
                    .mapNotNull { element ->
                        val link = element.selectFirst(".tit a") ?: return@mapNotNull null
                        val img = element.selectFirst(".pic img")
                        val coverUrl = img?.attr("abs:data-src")?.ifEmpty { img.attr("abs:src") } ?: ""
                        BookResult(
                            title = link.text(),
                            url = link.attr("abs:href").ifEmpty { baseUrl + link.attr("href") },
                            coverImageUrl = coverUrl
                        )
                    }

                PagedList(
                    list = books,
                    index = index,
                    isLastPage = books.isEmpty() || doc.selectFirst(".pages a[href*='/sort/latest-release/${page + 1}']") == null
                )
            }
        }


    override suspend fun getCatalogSearch(
        index: Int,
        input: String
    ): Response<PagedList<BookResult>> =
        withContext(Dispatchers.IO) {
            tryConnect {
                if (input.isBlank() || index > 0)
                    return@tryConnect PagedList.createEmpty(index = index)
                val url = "$baseUrl/search"
                val doc: Document = networkClient.post(url, mapOf("keyword" to input)).toDocument()
                val books = doc.select(".ul-list1 .li-row")
                    .mapNotNull { element ->
                        val link = element.selectFirst(".tit a") ?: return@mapNotNull null
                        val img = element.selectFirst(".pic img")
                        val coverUrl = img?.attr("abs:data-src")?.ifEmpty { img.attr("abs:src") } ?: ""
                        BookResult(
                            title = link.text(),
                            url = link.attr("abs:href").ifEmpty { baseUrl + link.attr("href") },
                            coverImageUrl = coverUrl
                        )
                    }

                PagedList(list = books, index = index, isLastPage = true)
            }
        }

}
