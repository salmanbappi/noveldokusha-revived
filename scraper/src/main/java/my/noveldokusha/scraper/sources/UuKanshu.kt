package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder

/**
 * Scraper for https://uukanshu.cc/
 * Migrated from dead uukanshu.com / uukanshu.net domains.
 */
class UuKanshu(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "uukanshu"
    override val nameStrId = R.string.source_name_uukanshu
    override val baseUrl = "https://uukanshu.cc/"
    override val catalogUrl = "https://uukanshu.cc/top/allvisit_1.html"
    override val language = LanguageCode.CHINESE

    override suspend fun getChapterTitle(doc: Document): String? =
        withContext(Dispatchers.Default) {
            doc.selectFirst("h1")?.text()?.trim()
        }

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        val content = doc.selectFirst("div.readcotent, div#contentbox")
        content?.let {
            it.select("script, style, ins, .ads").remove()
            TextExtractor.get(it).trim()
        } ?: ""
    }

    override suspend fun getBookCoverImageUrl(bookUrl: String): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            doc.selectFirst("img.thumbnail, dl.jieshao dt.jieshao-img img")
                ?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:image]")?.attr("content")
        }
    }

    override suspend fun getBookDescription(bookUrl: String): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
                ?: doc.selectFirst("dl.jieshao dd.jieshao_content h3")?.let { TextExtractor.get(it) }
        }
    }

    override suspend fun getChapterList(bookUrl: String): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val chapters = doc.select("#list-chapterAll a[href*='/book/']").map { anchor ->
                ChapterResult(
                    title = anchor.text().trim(),
                    url = anchor.attr("abs:href").ifBlank { URI(baseUrl).resolve(anchor.attr("href")).toString() }
                )
            }
            if (chapters.isNotEmpty()) return@tryConnect chapters.distinctBy { it.url }

            doc.select("ul#chapterList li")
                .reversed()
                .filterNot { it.hasClass("volume") }
                .mapNotNull { element ->
                    val anchor = element.selectFirst("a") ?: return@mapNotNull null
                    ChapterResult(
                        title = anchor.text().trim(),
                        url = anchor.attr("abs:href").ifBlank { URI(baseUrl).resolve(anchor.attr("href")).toString() }
                    )
                }
        }
    }

    override suspend fun getCatalogList(index: Int): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val page = index + 1
            val url = "${baseUrl}top/allvisit_$page.html"

            val doc = networkClient.get(url).toDocument()
            val items = doc.select(".bookbox")
                .mapNotNull {
                    val link = it.selectFirst(".bookname a[href]") ?: return@mapNotNull null
                    val img = it.selectFirst("img")?.attr("abs:src") ?: ""
                    val title = link.text().trim()
                    if (title.isBlank()) return@mapNotNull null

                    BookResult(
                        title = title,
                        url = link.attr("abs:href").ifBlank { URI(baseUrl).resolve(link.attr("href")).toString() },
                        coverImageUrl = img
                    )
                }

            val hasNext = doc.selectFirst("#pagelink a.next") != null
            PagedList(list = items, index = index, isLastPage = items.isEmpty() || !hasNext)
        }
    }

    override suspend fun getCatalogSearch(index: Int, input: String): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            if (input.isBlank())
                return@tryConnect PagedList.createEmpty(index = index)

            val page = index + 1
            val encoded = URLEncoder.encode(input.trim(), "UTF-8").replace("+", "%20")
            val url = "${baseUrl}search/$encoded/$page.html"

            val doc = networkClient.get(url).toDocument()
            val items = doc.select(".bookbox")
                .mapNotNull {
                    val link = it.selectFirst(".bookname a[href]") ?: return@mapNotNull null
                    val img = it.selectFirst("img")?.attr("abs:src") ?: ""
                    val title = link.text().trim()
                    if (title.isBlank()) return@mapNotNull null

                    BookResult(
                        title = title,
                        url = link.attr("abs:href").ifBlank { URI(baseUrl).resolve(link.attr("href")).toString() },
                        coverImageUrl = img
                    )
                }

            val hasNext = doc.selectFirst("#pagelink a.next") != null
            PagedList(list = items, index = index, isLastPage = items.isEmpty() || !hasNext)
        }
    }
}
