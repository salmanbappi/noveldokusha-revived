package my.noveldokusha.scraper.templates

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.tryConnect
import my.noveldokusha.network.tryFlatConnect
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Base abstract scraper template that implements common functionality for web novel sites.
 * Concrete scrapers extend this and provide CSS selectors for their specific site layout.
 *
 * This follows the template method pattern similar to lightnovel-crawler's Python templates.
 */
abstract class BaseScraperTemplate(
    protected val networkClient: NetworkClient
) : SourceInterface.Catalog {

    // CSS Selectors - Override these in subclasses for each site
    protected abstract val selectBookCover: String
    protected abstract val selectBookDescription: String
    protected abstract val selectChapterList: String
    protected abstract val selectChapterContent: String
    protected abstract val selectCatalogItems: String
    protected abstract val selectCatalogItemTitle: String
    protected abstract val selectCatalogItemUrl: String
    protected abstract val selectCatalogItemCover: String
    protected open val selectPaginationLastPage: String? = null

    // Optional CSS selectors for search functionality
    protected open val selectSearchItems: String? = null
    protected open val selectSearchItemTitle: String? = null
    protected open val selectSearchItemUrl: String? = null
    protected open val selectSearchItemCover: String? = null

    // Optional transformations
    protected open fun transformBookUrl(url: String): String = when {
        url.isBlank() -> ""
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        else -> baseUrl.trimEnd('/') + "/" + url.removePrefix("/")
    }

    protected open fun chapterUrlTransform(url: String): String = when {
        url.isBlank() -> ""
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        else -> baseUrl.trimEnd('/') + "/" + url.removePrefix("/")
    }

    protected open fun transformCoverUrl(url: String): String = when {
        url.isBlank() -> ""
        url.startsWith("http") -> url
        url.startsWith("//") -> "https:$url"
        else -> baseUrl.trimEnd('/') + "/" + url.removePrefix("/")
    }

    // Template methods with default implementations
    override suspend fun getChapterTitle(doc: Document): String? = null

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        doc.selectFirst(selectChapterContent)?.let { TextExtractor.get(it) } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            networkClient.get(bookUrl).toDocument()
                .selectFirst(selectBookCover)
                ?.let { extractImageUrl(it) }
                ?.let { transformCoverUrl(it) }
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            networkClient.get(bookUrl).toDocument()
                .selectFirst(selectBookDescription)
                ?.let { TextExtractor.get(it) }
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            fetchChapterList(bookUrl)
        }
    }

    protected open suspend fun fetchChapterList(bookUrl: String): List<ChapterResult> {
        return networkClient.get(bookUrl).toDocument()
            .select(selectChapterList)
            .map { element ->
                ChapterResult(
                    title = element.text(),
                    url = transformBookUrl(element.attr("href"))
                )
            }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        val url = buildCatalogUrl(index)
        tryFlatConnect {
            val doc = networkClient.get(url).toDocument()
            parseCatalogPage(doc, index)
        }
    }

    override suspend fun getCatalogSearch(
        index: Int,
        input: String
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        if (input.isBlank())
            return@withContext Response.Success(PagedList.createEmpty(index = index))

        val url = buildSearchUrl(index, input)
        tryFlatConnect {
            val doc = networkClient.get(url).toDocument()
            parseSearchPage(doc, index, input)
        }
    }

    protected abstract fun buildCatalogUrl(index: Int): String
    protected abstract fun buildSearchUrl(index: Int, input: String): String

    protected open suspend fun parseCatalogPage(doc: Document, index: Int): Response<PagedList<BookResult>> =
        withContext(Dispatchers.Default) {
            tryConnect {
                val books = doc.select(selectCatalogItems).mapNotNull { element ->
                    parseCatalogItem(element)
                }

                PagedList(
                    list = books,
                    index = index,
                    isLastPage = books.isEmpty() || isLastPage(doc)
                )
            }
        }

    protected open suspend fun parseSearchPage(doc: Document, index: Int, query: String): Response<PagedList<BookResult>> =
        withContext(Dispatchers.Default) {
            val searchItems = selectSearchItems ?: selectCatalogItems
            val searchTitle = selectSearchItemTitle ?: selectCatalogItemTitle
            val searchUrl = selectSearchItemUrl ?: selectCatalogItemUrl
            val searchCover = selectSearchItemCover ?: selectCatalogItemCover

            tryConnect {
                val books = doc.select(searchItems).mapNotNull { element ->
                    val titleEl = element.selectFirst(searchTitle)
                    val urlEl = element.selectFirst(searchUrl)
                    val title = titleEl?.text()?.trim()?.ifBlank {
                        titleEl.attr("title").ifBlank { element.selectFirst("img")?.attr("alt") ?: "" }
                    } ?: return@mapNotNull null
                    if (title.isBlank()) return@mapNotNull null
                    val url = urlEl?.attr("abs:href")?.ifBlank { urlEl.attr("href") } ?: return@mapNotNull null
                    if (url.isBlank()) return@mapNotNull null
                    val cover = element.selectFirst(searchCover)?.let { extractImageUrl(it) } ?: ""

                    BookResult(
                        title = title,
                        url = transformBookUrl(url),
                        coverImageUrl = processImageUrlWhen(transformCoverUrl(cover))
                    )
                }

                PagedList(
                    list = books,
                    index = index,
                    isLastPage = books.isEmpty() || isLastPage(doc)
                )
            }
        }

    protected open fun parseCatalogItem(element: Element): BookResult? {
        val titleEl = element.selectFirst(selectCatalogItemTitle)
        val urlEl = element.selectFirst(selectCatalogItemUrl) ?: return null
        val title = titleEl?.text()?.trim()?.ifBlank {
            urlEl.attr("title").ifBlank { element.selectFirst("img")?.attr("alt") ?: "" }
        } ?: return null
        if (title.isBlank()) return null
        val url = urlEl.attr("abs:href").ifBlank { urlEl.attr("href") }
        if (url.isBlank()) return null
        val cover = element.selectFirst(selectCatalogItemCover)?.let { extractImageUrl(it) } ?: ""

        return BookResult(
            title = title,
            url = transformBookUrl(url),
            coverImageUrl = processImageUrlWhen(transformCoverUrl(cover))
        )
    }

    protected open fun isLastPage(doc: Document): Boolean {
        return selectPaginationLastPage?.let { selector ->
            doc.selectFirst(selector)?.let { element ->
                // Check if element has "disabled" class or is marked as active
                element.hasClass("disabled") || element.hasClass("active")
            } ?: true
        } ?: true
    }
    // Fix cover image size, not work to NovelFull, AllNovel
    fun processImageUrlWhen(coverImageUrl: String?): String {
        if (coverImageUrl == null) return ""
        return when {
            coverImageUrl.contains("novel_200_89") -> coverImageUrl.replace("novel_200_89", "novel")
            coverImageUrl.contains("t-200x89") -> coverImageUrl.replace("t-200x89", "t-300x439")
            else -> coverImageUrl
        }
    }
    protected fun extractImageUrl(element: Element): String {
        val dataSrc = element.attr("abs:data-src").ifBlank { element.attr("data-src") }
        if (dataSrc.isNotBlank() && !dataSrc.startsWith("data:image")) return dataSrc
        val lazySrc = element.attr("abs:data-lazy-src").ifBlank { element.attr("data-lazy-src") }
        if (lazySrc.isNotBlank() && !lazySrc.startsWith("data:image")) return lazySrc
        val src = element.attr("abs:src").ifBlank { element.attr("src") }
        if (src.isNotBlank() && !src.startsWith("data:image")) return src
        return ""
    }
}
