package my.noveldokusha.scraper.sources

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.addPath
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toUrlBuilderSafe
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

class Wuxia(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "wuxia"
    override val nameStrId = R.string.source_name_wuxia
    override val baseUrl = "https://wuxia.click"
    override val catalogUrl = "https://wuxia.click/browse"
    override val language = LanguageCode.ENGLISH

    private val gson = Gson()
    private val cdnBase = "https://cdn.wuxiaworld.eu"

    private fun extractNextData(doc: Document): JsonObject? {
        val scriptData = doc.selectFirst("#__NEXT_DATA__")?.html() ?: return null
        return try {
            gson.fromJson(scriptData, JsonObject::class.java)
        } catch (_: Exception) {
            null
        }
    }

    private fun buildCoverUrl(obj: JsonObject, size: Int = 240): String {
        val coverKey = obj.get("coverKey")?.takeIf { !it.isJsonNull }?.asString
        if (!coverKey.isNullOrBlank()) return "$cdnBase/$coverKey-$size.webp"
        val coverOriginal = obj.get("coverOriginal")?.takeIf { !it.isJsonNull }?.asString
        if (!coverOriginal.isNullOrBlank()) {
            return if (coverOriginal.startsWith("http")) coverOriginal else "$cdnBase/$coverOriginal"
        }
        val image = obj.get("image")?.takeIf { !it.isJsonNull }?.asString
        if (!image.isNullOrBlank()) return image
        return ""
    }

    private fun parseItemsArray(items: JsonArray?): List<BookResult> {
        if (items == null) return emptyList()
        val books = mutableListOf<BookResult>()
        for (el in items) {
            val n = el.asJsonObject
            val slug = n.get("slug")?.takeIf { !it.isJsonNull }?.asString ?: continue
            val title = (n.get("title") ?: n.get("name"))?.takeIf { !it.isJsonNull }?.asString ?: continue
            books.add(
                BookResult(
                    title = title,
                    url = "$baseUrl/novel/$slug",
                    coverImageUrl = buildCoverUrl(n, 240)
                )
            )
        }
        return books
    }

    override suspend fun getChapterTitle(doc: Document): String? = withContext(Dispatchers.Default) {
        val pageProps = extractNextData(doc)?.getAsJsonObject("props")?.getAsJsonObject("pageProps")
        val chapterTitle = pageProps?.getAsJsonObject("data")
            ?.getAsJsonObject("chapter")
            ?.get("title")?.takeIf { !it.isJsonNull }?.asString
        chapterTitle ?: doc.selectFirst("h1")?.text()
    }

    override suspend fun getChapterText(
        doc: Document
    ): String = withContext(Dispatchers.Default) {
        val pageProps = extractNextData(doc)?.getAsJsonObject("props")?.getAsJsonObject("pageProps")
        val paragraphs = pageProps?.getAsJsonObject("data")
            ?.getAsJsonObject("chapter")
            ?.getAsJsonArray("paragraphs")
        if (paragraphs != null && paragraphs.size() > 0) {
            val html = paragraphs.joinToString("\n") { "<p>${it.asString}</p>" }
            return@withContext TextExtractor.get(Jsoup.parseBodyFragment(html).body())
        }
        doc.selectFirst("div.panel-body.article, .prose, article")?.let { TextExtractor.get(it) } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val novel = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("novel")
            val fromJson = novel?.let { buildCoverUrl(it, 480) }?.takeIf { it.isNotBlank() }
            fromJson ?: doc.selectFirst("img[src*='cdn.wuxiaworld.eu'], .imageCover img[src]")
                ?.attr("abs:src")
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val desc = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("novel")
                ?.get("description")?.takeIf { !it.isJsonNull }?.asString
            desc ?: doc.selectFirst("div[itemprop=description]")?.let { TextExtractor.get(it) }
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val cleanBookUrl = bookUrl.split("?")[0].trimEnd('/')
            val slug = cleanBookUrl.substringAfterLast("/")
            val chapters = mutableListOf<ChapterResult>()

            val firstDoc = networkClient.get(cleanBookUrl).toDocument()
            val pageProps = extractNextData(firstDoc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
            val toc = pageProps?.getAsJsonObject("toc")
            val rangesCount = toc?.getAsJsonArray("ranges")?.size() ?: 1

            fun addTocItems(tocObj: JsonObject?) {
                val items = tocObj?.getAsJsonArray("items") ?: return
                for (item in items) {
                    val c = item.asJsonObject
                    val number = c.get("number")?.takeIf { !it.isJsonNull }?.asInt ?: continue
                    val title = c.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "Chapter $number"
                    chapters.add(
                        ChapterResult(
                            title = title,
                            url = "$baseUrl/chapter/$slug-$number"
                        )
                    )
                }
            }

            addTocItems(toc)

            for (page in 2..rangesCount) {
                val pageDoc = networkClient.get("$cleanBookUrl?page=$page").toDocument()
                val pageToc = extractNextData(pageDoc)
                    ?.getAsJsonObject("props")
                    ?.getAsJsonObject("pageProps")
                    ?.getAsJsonObject("toc")
                addTocItems(pageToc)
            }

            if (chapters.isNotEmpty()) {
                return@tryConnect chapters.distinctBy { it.url }
            }

            // HTML fallback
            firstDoc.select("a[href*='/chapter/']").map {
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
            val url = catalogUrl.toUrlBuilderSafe().add("page", page).toString()
            val doc = networkClient.get(url).toDocument()
            val listing = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("listing")
            val books = parseItemsArray(listing?.getAsJsonArray("items")).distinctBy { it.url }
            val currentPage = listing?.get("page")?.takeIf { !it.isJsonNull }?.asInt ?: page
            val totalPages = listing?.get("totalPages")?.takeIf { !it.isJsonNull }?.asInt ?: currentPage
            PagedList(
                list = books,
                index = index,
                isLastPage = books.isEmpty() || currentPage >= totalPages
            )
        }
    }

    override suspend fun getCatalogSearch(
        index: Int,
        input: String
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        if (input.isBlank())
            return@withContext Response.Success(PagedList.createEmpty(index = index))

        tryConnect {
            val page = index + 1
            val url = baseUrl.toUrlBuilderSafe()
                .addPath("search", input)
                .add("page", page)
                .toString()
            val doc = networkClient.get(url).toDocument()
            val result = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("result")
            val books = parseItemsArray(result?.getAsJsonArray("items")).distinctBy { it.url }
            val currentPage = result?.get("page")?.takeIf { !it.isJsonNull }?.asInt ?: page
            val totalPages = result?.get("totalPages")?.takeIf { !it.isJsonNull }?.asInt ?: currentPage
            PagedList(
                list = books,
                index = index,
                isLastPage = books.isEmpty() || currentPage >= totalPages
            )
        }
    }
}
