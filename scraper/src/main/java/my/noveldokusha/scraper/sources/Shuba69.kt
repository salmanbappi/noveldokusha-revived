package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.postRequest
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import okhttp3.FormBody
import org.jsoup.nodes.Document
import java.nio.charset.Charset

/**
 * Novel main page (chapter list) example:
 * https://www.69shuba.com/book/48273.htm
 * Chapter url example:
 * https://www.69shuba.com/txt/48273/41052019
 */
class Shuba69(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "69shuba"
    override val nameStrId = R.string.source_name_69shuba
    override val baseUrl = "https://www.69shuba.com"
    override val catalogUrl = "https://www.69shuba.com/novels/class/0.htm"
    override val language = LanguageCode.CHINESE

    // Use GBK encoding for this site
    private val charset = "GBK"

    override suspend fun getChapterTitle(doc: Document): String? =
        doc.selectFirst(".txtnav h1")?.text()

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        doc.selectFirst(".txtnav")?.let { element ->
            element.select("h1, .top_navigation, .bottom_navigation, script, style, .txtright, div.ad_content, .inline-ad").remove()
            TextExtractor.get(element).trim()
        } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument(charset)
            doc.selectFirst(".bookimg2 img")?.attr("abs:src")
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument(charset)
            doc.selectFirst(".navtxt p, .navtxt")?.text()
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val novelId = bookUrl.substringAfterLast("/").substringBefore(".")
            val chapterListUrl = "$baseUrl/book/$novelId/"
            
            val doc = networkClient.get(chapterListUrl).toDocument(charset)
            doc.select("#catalog ul li a[href*='/txt/']")
                .mapNotNull {
                    val title = it.text().trim()
                    val url = it.attr("abs:href")
                    if (title.isBlank() || url.isBlank()) null else ChapterResult(title = title, url = url)
                }
                .reversed()
                .distinctBy { it.url }
        }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val page = index + 1
            val url = if (page == 1) catalogUrl else "$baseUrl/novels/newhot_0_0_$page.htm"

            val doc = networkClient.get(url).toDocument(charset)
            val books = parseBooks(doc)

            val hasNext = doc.selectFirst("a[href*='newhot_0_0_${page + 1}.htm']") != null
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

            val body = FormBody.Builder(Charset.forName(charset))
                .add("searchkey", input)
                .add("searchtype", "all")
                .build()
            val req = postRequest("$baseUrl/modules/article/search.php", body = body)
            val doc = networkClient.call(req, followRedirects = true).toDocument(charset)

            val books = parseBooks(doc)

            PagedList(
                list = books,
                index = index,
                isLastPage = true
            )
        }
    }

    private fun parseBooks(doc: Document): List<BookResult> {
        return doc.select("ul#article_list_content li, .newbox ul li, .newbook li, .library li").mapNotNull { item ->
            val link = item.select(".newnav h3 a:not(.imgbox), h3 a:not(.imgbox), .newbookname a:not(.imgbox)")
                .firstOrNull { it.text().isNotBlank() }
                ?: item.selectFirst(".newnav h3 a:not(.imgbox)")
                ?: item.selectFirst("h3 a:not(.imgbox)")
                ?: item.selectFirst(".newbookname a:not(.imgbox)")
                ?: item.selectFirst("a:not(.imgbox):not(:has(img))")
                ?: item.selectFirst("a[href]")
                ?: return@mapNotNull null
            val img = item.selectFirst("img")
            val title = link.text().trim()
                .ifBlank { img?.attr("alt")?.trim() ?: "" }
                .ifBlank { link.attr("title").trim() }
            val url = link.attr("abs:href")
            if (title.isBlank() || url.isBlank()) return@mapNotNull null
            val bookCover = img?.attr("abs:data-src")?.takeIf { it.isNotBlank() && !it.contains("nocover") }
                ?: img?.attr("abs:src")?.takeIf { it.isNotBlank() && !it.contains("nocover") }
                ?: ""

            BookResult(
                title = title,
                url = url,
                coverImageUrl = bookCover
            )
        }
    }
}