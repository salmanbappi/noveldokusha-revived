package my.noveldokusha.scraper.sources

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.add
import my.noveldokusha.network.addPath
import my.noveldokusha.network.getRequest
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toUrlBuilderSafe
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.domain.ChapterResult
import my.noveldokusha.scraper.templates.BaseNovelFullScraper
import okhttp3.Headers
import org.jsoup.nodes.Document

class NovelBinCom(
    networkClient: NetworkClient
) : BaseNovelFullScraper(networkClient) {
    override val id = "novelbin_com"
    override val nameStrId = R.string.source_name_novelbin_com
    override val baseUrl = "https://novelbin.com/"
    override val catalogUrl = "https://novelbin.com/sort/latest"
    override val iconUrl = "https://novelbin.com/favicon.ico"
    override val language = LanguageCode.ENGLISH

    override val novelIdSelector = "#rating[data-novel-id]"
    override val ajaxChapterPath = "ajax/chapter-archive"

    override val selectCatalogItems = ".list-novel .row"
    override val selectCatalogItemTitle = "h3.novel-title a"
    override val selectCatalogItemUrl = "h3.novel-title a"
    override val selectCatalogItemCover = "img"

    override val selectSearchItems = ".list-novel .row"
    override val selectSearchItemTitle = "h3.novel-title a"
    override val selectSearchItemUrl = "h3.novel-title a"
    override val selectSearchItemCover = "img"

    override fun buildCatalogUrl(index: Int): String {
        val page = index + 1
        return catalogUrl.toUrlBuilderSafe().apply {
            if (page > 1) add("page", page)
        }.toString()
    }

    override fun buildSearchUrl(index: Int, input: String): String {
        val page = index + 1
        return baseUrl.toUrlBuilderSafe()
            .addPath("search")
            .add("keyword", input)
            .apply {
                if (page > 1) add("page", page)
            }
            .toString()
    }

    override suspend fun getChapterTitle(doc: Document): String? =
        doc.selectFirst(".chr-title, .chapter-title, h2 > .title-chapter")?.text()?.trim()

    override fun isLastPage(doc: Document): Boolean {
        return doc.selectFirst("ul.pagination li.next:not(.disabled) a") == null
    }

    override suspend fun fetchChapterListViaAjax(bookUrl: String): List<ChapterResult> =
        withContext(Dispatchers.Default) {
            try {
                val doc = networkClient.get(bookUrl).toDocument()
                val novelId = doc.selectFirst(novelIdSelector)?.attr(novelIdAttribute)
                    ?.takeIf { it.isNotBlank() }
                    ?: doc.selectFirst("meta[property=og:url]")?.attr("content")
                        ?.toUrlBuilderSafe()?.build()?.lastPathSegment
                    ?: throw Exception("Novel ID not found")

                val ajaxUrl = baseUrl.toUrlBuilderSafe()
                    .addPath("ajax", "chapter-archive")
                    .add("novelId", novelId)
                    .toString()

                val request = getRequest(
                    url = ajaxUrl,
                    headers = Headers.Builder()
                        .add("Accept", "*/*")
                        .add("X-Requested-With", "XMLHttpRequest")
                        .add("Referer", "$bookUrl#tab-chapters-title")
                        .build()
                )

                networkClient.call(request)
                    .toDocument()
                    .select("ul.list-chapter li a, a[href]")
                    .map { element ->
                        ChapterResult(
                            title = element.attr("title").ifBlank { element.text() },
                            url = element.attr("abs:href").ifBlank { chapterUrlTransform(element.attr("href")) }
                        )
                    }
            } catch (e: Exception) {
                networkClient.get(bookUrl).toDocument()
                    .select("ul.list-chapter li a, .list-chapter li a")
                    .map { element ->
                        ChapterResult(
                            title = element.attr("title").ifBlank { element.text() },
                            url = element.attr("abs:href").ifBlank { chapterUrlTransform(element.attr("href")) }
                        )
                    }
            }
        }
}
