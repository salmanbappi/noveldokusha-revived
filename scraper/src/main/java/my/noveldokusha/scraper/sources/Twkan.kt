package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.postPayload
import my.noveldokusha.network.postRequest
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Novel main page example:
 * https://twkan.com/book/127461.html
 * Chapter list index example:
 * https://twkan.com/book/127461/index.html
 * Chapter url example:
 * https://twkan.com/txt/127461/61374331
 */
class Twkan(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "twkan"
    override val nameStrId = R.string.source_name_twkan
    override val baseUrl = "https://twkan.com"
    override val catalogUrl = "https://twkan.com/novels/hot"
    override val language = LanguageCode.CHINESE

    override suspend fun getChapterTitle(doc: Document): String? =
        (doc.selectFirst(".txtnav h1") ?: doc.selectFirst("h1"))?.text()?.trim()

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        val container = doc.selectFirst("#txtcontent0")
            ?: doc.selectFirst(".txtnav")
            ?: doc.selectFirst(".content, #content")
        container?.let { element ->
            element.select("h1, .txtinfo, .txtcenter, #txtright, .baocuo, script, ins, .ads, .bottom-ad").remove()
            TextExtractor.get(element).trim()
        } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val img = doc.selectFirst(".bookimg2 img, .book-img img")
            img?.attr("abs:data-src")?.takeIf { it.isNotBlank() && !it.contains("nocover") }
                ?: img?.attr("abs:src")?.takeIf { it.isNotBlank() && !it.contains("nocover") }
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            doc.selectFirst(".navtxt p, .navtxt, .book-intro")?.let { TextExtractor.get(it).trim() }
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val cleanBookUrl = bookUrl.substringBefore("?").trimEnd('/')
            val novelId = cleanBookUrl.substringAfterLast("/").removeSuffix(".html").trim()

            if (novelId.isNotBlank()) {
                val ajaxChapters = runCatching {
                    networkClient.get("$baseUrl/ajax_novels/chapterlist/$novelId.html")
                        .toDocument()
                        .select("a[href*='/txt/']")
                        .mapNotNull {
                            val title = it.text().trim()
                            val url = it.attr("abs:href")
                            if (title.isBlank() || url.isBlank()) null else ChapterResult(title = title, url = url)
                        }
                        .distinctBy { it.url }
                }.getOrDefault(emptyList())
                if (ajaxChapters.isNotEmpty()) return@tryConnect ajaxChapters
            }

            val indexUrl = if (cleanBookUrl.endsWith(".html")) {
                cleanBookUrl.removeSuffix(".html") + "/index.html"
            } else {
                "$cleanBookUrl/index.html"
            }

            val indexDoc = networkClient.get(indexUrl).toDocument()
            val chapters = indexDoc.select("#allchapter ul li a[href*='/txt/'], .catalog ul li a[href*='/txt/']").mapNotNull {
                val title = it.text().trim()
                val url = it.attr("abs:href")
                if (title.isBlank() || url.isBlank()) null else ChapterResult(title = title, url = url)
            }
            if (chapters.isNotEmpty()) return@tryConnect chapters.distinctBy { it.url }

            val doc = networkClient.get(bookUrl).toDocument()
            doc.select(".quancheng ul li a[href*='/txt/'], .chapter-list a[href*='/txt/'], a[href*='/txt/']").mapNotNull {
                val title = it.text().trim()
                val url = it.attr("abs:href")
                if (title.isBlank() || url.isBlank()) null else ChapterResult(title = title, url = url)
            }.distinctBy { it.url }
        }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val page = index + 1
            val url = if (page == 1) catalogUrl else "$baseUrl/novels/newhot_0_0_$page.html"

            val doc = networkClient.get(url).toDocument()
            val books = parseBooks(doc)

            val hasNext = doc.selectFirst("a[href*='newhot_0_0_${page + 1}.html'], .page a:contains(下一頁)") != null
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

            val page = index + 1
            val encoded = URLEncoder.encode(input, "UTF-8").replace("+", "%20")
            val doc = if (page == 1) {
                val req = postRequest("$baseUrl/search").postPayload {
                    add("searchkey", input)
                    add("searchtype", "all")
                }
                networkClient.call(req, followRedirects = true).toDocument()
            } else {
                networkClient.get("$baseUrl/search/$encoded/$page.html").toDocument()
            }

            val books = parseBooks(doc)
            val hasNext = doc.selectFirst(".pagelink a[href*='/${page + 1}.html'], .pages a[href*='/${page + 1}.html']") != null
            PagedList(
                list = books,
                index = index,
                isLastPage = books.isEmpty() || !hasNext
            )
        }
    }

    private fun parseBooks(doc: Document): List<BookResult> {
        return doc.select("ul#article_list_content li, .newbox ul li, .book-list li").mapNotNull { item ->
            val link = item.select(".newnav h3 a:not(.imgbox), h3 a:not(.imgbox), .book-name a:not(.imgbox)")
                .firstOrNull { it.text().isNotBlank() }
                ?: item.selectFirst(".newnav h3 a:not(.imgbox), h3 a:not(.imgbox), .book-name a:not(.imgbox)")
                ?: item.selectFirst("a[href]")
                ?: return@mapNotNull null
            val img = item.selectFirst("img")
            val title = link.text().trim()
                .ifBlank { img?.attr("alt")?.trim() ?: "" }
                .ifBlank { link.attr("title").trim() }
            val bookUrl = link.attr("abs:href")
            if (title.isBlank() || bookUrl.isBlank()) return@mapNotNull null
            val bookCover = img?.attr("abs:data-src")?.takeIf { it.isNotBlank() && !it.contains("nocover") }
                ?: img?.attr("abs:src")?.takeIf { it.isNotBlank() && !it.contains("nocover") }
                ?: ""

            BookResult(
                title = title,
                url = bookUrl,
                coverImageUrl = bookCover
            )
        }
    }
}