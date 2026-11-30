package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toUrlBuilderSafe
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import my.noveldokusha.scraper.templates.BaseNovelFullScraper
import org.jsoup.nodes.Document

class NovelHall(
    networkClient: NetworkClient
) : BaseNovelFullScraper(networkClient) {
    override val id = "novelhall"
    override val nameStrId = R.string.source_name_novelhall
    override val baseUrl = "https://www.novelhall.com/"
    override val catalogUrl = "https://www.novelhall.com/all2022.html"
    override val language = LanguageCode.ENGLISH

    // NovelHall-specific selectors
    override val selectBookCover = ".book-img.hidden-xs img[src]"
    override val selectBookDescription = "span.js-close-wrap"
    override val selectChapterList = "#morelist a[href]"
    override val selectChapterContent = "div#htmlContent"
    override val selectCatalogItems = "li.btm"
    override val selectPaginationLastPage = "div.page-nav span:last-child"
    override val selectSearchItems: String = "td:nth-child(2) a[href]"
    // NovelHall uses direct chapter list, not ajax
    override val useAjaxChapterLoading = false

    override suspend fun getChapterTitle(doc: Document): String? = withContext(Dispatchers.Default) {
        doc.selectFirst(".single-header h1, h1")?.text()?.trim()
    }

    override fun buildCatalogUrl(index: Int): String {
        val page = index + 1
        return if (page == 1) "${baseUrl}all2022.html"
        else "${baseUrl}all2022-$page.html"
    }

    override fun buildSearchUrl(index: Int, input: String): String {
        return baseUrl.toUrlBuilderSafe()
            .add("s", "so")
            .add("module", "book")
            .add("keyword", input)
            .toString()
    }

    override suspend fun getCatalogSearch(
        index: Int,
        input: String
    ): Response<PagedList<BookResult>> {
        if (input.isBlank() || index > 0)
            return Response.Success(PagedList.createEmpty(index = index))
        return super.getCatalogSearch(index, input)
    }

    override suspend fun parseSearchPage(
        doc: Document,
        index: Int,
        query: String
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val books = doc.select(selectSearchItems).mapNotNull { element ->
                val title = element.text().takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val url = element.attr("abs:href").ifBlank { transformBookUrl(element.attr("href")) }
                if (url.isBlank()) return@mapNotNull null
                BookResult(
                    title = title,
                    url = url,
                    coverImageUrl = ""
                )
            }
            PagedList(
                list = books,
                index = index,
                isLastPage = true
            )
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            networkClient.get(bookUrl)
                .toDocument()
                .select(selectChapterList)
                .map {
                    val href = it.attr("abs:href").ifEmpty {
                        val h = it.attr("href") ?: ""
                        if (h.startsWith("http")) h else if (h.startsWith("/")) baseUrl.trimEnd('/') + h else baseUrl.trimEnd('/') + "/" + h
                    }
                    ChapterResult(
                        title = it.text() ?: "",
                        url = href
                    )
                }
        }
    }

    override fun isLastPage(doc: Document): Boolean {
        val nav = doc.selectFirst("div.page-nav") ?: return true
        val last = nav.children().lastOrNull() ?: return true
        return last.tagName() == "span"
    }
}
