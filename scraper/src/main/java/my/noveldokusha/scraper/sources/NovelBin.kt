package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.addPath
import my.noveldokusha.network.getRequest
import my.noveldokusha.network.ifCase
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

class NovelBin(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "novelbin"
    override val nameStrId = R.string.source_name_novelbin
    override val baseUrl = "https://novelping.com"
    override val catalogUrl = "https://novelping.com/sort/popular"
    override val language = LanguageCode.ENGLISH

    private suspend fun getPagesList(index: Int, url: String) =
        withContext(Dispatchers.Default) {
            tryConnect {
                networkClient.get(url).toDocument().run {
                    val isLastPage = selectFirst("ul.pagination li.next:not(.disabled) a") == null
                    val bookResults =
                        select(".list-novel .row").mapNotNull {
                            val link = it.selectFirst("h3.novel-title a") ?: return@mapNotNull null
                            val img = it.selectFirst("img")
                            val bookCover =
                                img?.attr("abs:data-src")?.takeIf { s -> s.isNotBlank() }
                                    ?: img?.attr("abs:src")?.takeIf { s -> s.isNotBlank() }
                                    ?: ""
                            BookResult(
                                title = link.text(),
                                url = link.attr("abs:href"),
                                coverImageUrl = bookCover
                            )
                        }
                    PagedList(list = bookResults, index = index, isLastPage = isLastPage)
                }
            }
        }

    override suspend fun getChapterTitle(doc: Document): String =
        doc.selectFirst(".chr-title, .chapter-title, h2 > .title-chapter")?.text()?.trim() ?: ""

    override suspend fun getChapterText(doc: Document): String =
        doc.selectFirst("#chr-content")?.let { TextExtractor.get(it) } ?: ""

    override suspend fun getBookCoverImageUrl(bookUrl: String): Response<String?> =
        withContext(Dispatchers.Default) {
            tryConnect {
                networkClient
                    .get(bookUrl)
                    .toDocument()
                    .selectFirst("meta[itemprop=image]")
                    ?.attr("content")
            }
        }

    override suspend fun getBookDescription(bookUrl: String): Response<String?> =
        withContext(Dispatchers.Default) {
            tryConnect {
                networkClient.get(bookUrl).toDocument().selectFirst("div.desc-text")?.text()
            }
        }

    override suspend fun getChapterList(bookUrl: String) =
        withContext(Dispatchers.Default) {
            tryConnect {
                val bookDoc = networkClient.get(bookUrl).toDocument()
                val keyId = bookDoc.selectFirst("#rating[data-novel-id]")
                    ?.attr("data-novel-id")
                    ?.takeIf { it.isNotBlank() }
                    ?: bookDoc.selectFirst("meta[property=og:url]")
                        ?.attr("content")
                        ?.takeIf { it.isNotBlank() }
                        ?.toUrlBuilderSafe()
                        ?.build()
                        ?.lastPathSegment
                    ?: bookUrl.substringBefore("?").trimEnd('/').substringAfterLast('/')

                val ajaxDoc = getRequest(
                    url =
                    baseUrl
                        .toUrlBuilderSafe()
                        .addPath("ajax", "chapter-archive")
                        .add("novelId" to keyId)
                        .toString(),
                    headers =
                    Headers.Builder()
                        .add("Accept", "*/*")
                        .add("X-Requested-With", "XMLHttpRequest")
                        .add(
                            "User-Agent",
                            "Mozilla/5.0 (Android 13; Mobile; rv:125.0) Gecko/125.0 Firefox/125.0"
                        )
                        .add("Referer", "$bookUrl#tab-chapters-title")
                        .build()
                )
                    .let { networkClient.call(it) }
                    .toDocument()

                val directLinks = ajaxDoc.select("ul.list-chapter li a, [data-chapter-item] a")
                val links = if (directLinks.isNotEmpty()) {
                    directLinks
                } else {
                    val templateHtml = ajaxDoc.selectFirst("template[data-chapter-item-template], template")?.html() ?: ""
                    if (templateHtml.isNotBlank()) {
                        Jsoup.parseBodyFragment(templateHtml, baseUrl).select("li a, a[href]")
                    } else {
                        bookDoc.select("ul.list-chapter li a, .list-chapter li a")
                    }
                }

                links.mapNotNull {
                    val href = it.attr("abs:href").ifBlank { it.attr("href") }
                    if (href.isBlank()) return@mapNotNull null
                    ChapterResult(
                        title = it.selectFirst(".chapter-title")?.text()?.trim()?.ifBlank { null }
                            ?: it.attr("title").ifBlank { it.text() }.trim(),
                        url = href
                    )
                }.distinctBy { it.url }
            }
        }

    override suspend fun getCatalogList(index: Int): Response<PagedList<BookResult>> =
        withContext(Dispatchers.Default) {
            val page = index + 1
            val url =
                catalogUrl
                    .toUrlBuilderSafe()
                    .ifCase(page > 1) { add("page", page.toString()) }
                    .toString()
            getPagesList(index, url)
        }

    override suspend fun getCatalogSearch(
        index: Int,
        input: String,
    ): Response<PagedList<BookResult>> =
        withContext(Dispatchers.Default) {
            if (input.isBlank())
                return@withContext Response.Success(PagedList.createEmpty(index = index))
            val page = index + 1
            val url =
                baseUrl
                    .toUrlBuilderSafe()
                    .addPath("search")
                    .add("keyword" to input)
                    .ifCase(page > 1) { add("page", page.toString()) }
                    .toString()
            getPagesList(index, url)
        }
}