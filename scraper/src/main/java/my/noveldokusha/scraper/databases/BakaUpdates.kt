package my.noveldokusha.scraper.databases

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response.Success
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.postJson
import my.noveldokusha.network.postRequest
import my.noveldokusha.network.toJson
import my.noveldokusha.network.tryFlatConnect
import my.noveldokusha.scraper.DatabaseInterface
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SearchGenre
import my.noveldokusha.scraper.domain.BookResult

/**
 * Novel database using MangaUpdates v1 REST API (api.mangaupdates.com/v1).
 */
class BakaUpdates(
    private val networkClient: NetworkClient
) : DatabaseInterface {
    override val id = "baka_updates"
    override val nameStrId = R.string.database_name_baka_updates
    override val baseUrl = "https://www.mangaupdates.com/"

    private val apiBase = "https://api.mangaupdates.com/v1"

    private fun String.removeNovelTag() = this.removeSuffix("(Novel)").trim()

    private fun extractBase36Id(url: String): Long? {
        val after = when {
            url.contains("/series/") -> url.substringAfter("/series/")
            url.contains("/author/") -> url.substringAfter("/author/")
            else -> return null
        }
        val slug = after.substringBefore("/").substringBefore("?").trim()
        return runCatching { java.lang.Long.parseLong(slug, 36) }.getOrNull()
    }

    override suspend fun getCatalog(index: Int) = withContext(Dispatchers.Default) {
        val payload = JsonObject().apply {
            add("type", JsonArray().apply { add("Novel") })
            addProperty("orderby", "rating")
            addProperty("page", index + 1)
            addProperty("perpage", 50)
        }
        searchSeries(index, payload)
    }

    override suspend fun getAuthorData(authorUrl: String) = withContext(Dispatchers.Default) {
        tryFlatConnect("authorUrl: $authorUrl") {
            val authorId = extractBase36Id(authorUrl)
                ?: throw IllegalArgumentException("Invalid MangaUpdates author URL: $authorUrl")

            val authorObj = networkClient.get("$apiBase/authors/$authorId").toJson().asJsonObject
            val seriesReq = postRequest("$apiBase/authors/$authorId/series")
                .addHeader("Content-Type", "application/json")
                .postJson("{}")
            val seriesObj = networkClient.call(seriesReq).toJson().asJsonObject

            val name = authorObj.get("name")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val actualName = authorObj.get("actualname")?.takeIf { !it.isJsonNull }?.asString
            val comments = authorObj.get("comments")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val coverImageUrl = authorObj.getAsJsonObject("image")
                ?.getAsJsonObject("url")
                ?.get("original")?.takeIf { !it.isJsonNull }?.asString

            val associatedNames = buildList {
                if (!actualName.isNullOrBlank()) add(actualName)
                authorObj.getAsJsonArray("associated")?.forEach {
                    val alt = it.asJsonObject.get("name")?.takeIf { n -> !n.isJsonNull }?.asString
                    if (!alt.isNullOrBlank()) add(alt)
                }
            }.distinct()

            val seriesList = seriesObj.getAsJsonArray("series_list")
            val genresSet = linkedSetOf<String>()
            val books = seriesList?.mapNotNull { el ->
                val s = el.asJsonObject
                val title = s.get("title")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
                val url = s.get("url")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
                s.getAsJsonArray("genres")?.forEach { g ->
                    if (!g.isJsonNull) genresSet.add(g.asString)
                }
                if (!title.endsWith("(Novel)")) return@mapNotNull null
                BookResult(title = title.removeNovelTag(), url = url)
            } ?: emptyList()

            DatabaseInterface.AuthorData(
                name = name.removeNovelTag(),
                description = comments,
                associatedNames = associatedNames,
                books = books,
                genres = genresSet.toList(),
                coverImageUrl = coverImageUrl
            ).let(::Success)
        }
    }

    override suspend fun getSearchFilters() = withContext(Dispatchers.Default) {
        tryFlatConnect {
            val arr = networkClient.get("$apiBase/genres").toJson().asJsonArray
            arr.mapNotNull { el ->
                val genre = el.asJsonObject.get("genre")?.takeIf { !it.isJsonNull }?.asString?.trim()
                    ?: return@mapNotNull null
                SearchGenre(
                    id = genre,
                    genreName = genre
                )
            }.let(::Success)
        }
    }

    override suspend fun searchByTitle(
        index: Int,
        input: String
    ) = withContext(Dispatchers.Default) {
        val payload = JsonObject().apply {
            add("type", JsonArray().apply { add("Novel") })
            addProperty("search", input)
            addProperty("page", index + 1)
            addProperty("perpage", 50)
        }
        searchSeries(index, payload)
    }

    override suspend fun searchByFilters(
        index: Int,
        genresIncludedId: List<String>,
        genresExcludedId: List<String>
    ) = withContext(Dispatchers.Default) {
        val payload = JsonObject().apply {
            add("type", JsonArray().apply { add("Novel") })
            if (genresIncludedId.isNotEmpty()) {
                add("genre", JsonArray().apply { genresIncludedId.forEach { add(it) } })
            }
            if (genresExcludedId.isNotEmpty()) {
                add("exclude_genre", JsonArray().apply { genresExcludedId.forEach { add(it) } })
            }
            addProperty("page", index + 1)
            addProperty("perpage", 50)
        }
        searchSeries(index, payload)
    }

    private suspend fun searchSeries(
        index: Int,
        payload: JsonObject
    ) = withContext(Dispatchers.Default) {
        tryFlatConnect("index: $index\npayload: $payload") {
            val request = postRequest("$apiBase/series/search")
                .addHeader("Content-Type", "application/json")
                .postJson(payload.toString())

            val obj = networkClient.call(request).toJson().asJsonObject
            val totalHits = obj.get("total_hits")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            val page = obj.get("page")?.takeIf { !it.isJsonNull }?.asInt ?: (index + 1)
            val perPage = obj.get("per_page")?.takeIf { !it.isJsonNull }?.asInt ?: 50
            val results = obj.getAsJsonArray("results") ?: JsonArray()

            val books = results.mapNotNull { el ->
                val rec = el.asJsonObject.getAsJsonObject("record") ?: return@mapNotNull null
                val title = rec.get("title")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
                val url = rec.get("url")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
                val cover = rec.getAsJsonObject("image")
                    ?.getAsJsonObject("url")
                    ?.let { u ->
                        u.get("thumb")?.takeIf { !it.isJsonNull }?.asString
                            ?: u.get("original")?.takeIf { !it.isJsonNull }?.asString
                    } ?: ""
                val desc = rec.get("description")?.takeIf { !it.isJsonNull }?.asString ?: ""
                BookResult(
                    title = title.removeNovelTag(),
                    url = url,
                    coverImageUrl = cover,
                    description = desc
                )
            }

            Success(
                PagedList(
                    list = books,
                    index = index,
                    isLastPage = books.isEmpty() || (page * perPage >= totalHits)
                )
            )
        }
    }

    override suspend fun getBookData(
        bookUrl: String
    ) = withContext(Dispatchers.Default) {
        tryFlatConnect("bookUrl: $bookUrl") {
            val seriesId = extractBase36Id(bookUrl)
                ?: bookUrl.substringAfter("id=").substringBefore("&").toLongOrNull()
                ?: throw IllegalArgumentException("Invalid MangaUpdates series URL: $bookUrl")

            val doc = networkClient.get("$apiBase/series/$seriesId").toJson().asJsonObject

            val relatedBooks = doc.getAsJsonArray("related_series")?.mapNotNull { el ->
                val r = el.asJsonObject
                val title = r.get("related_series_name")?.takeIf { !it.isJsonNull }?.asString
                    ?: return@mapNotNull null
                val url = r.get("related_series_url")?.takeIf { !it.isJsonNull }?.asString
                    ?: return@mapNotNull null
                BookResult(title = title.removeNovelTag(), url = url)
            } ?: emptyList()

            val similarRecommended = doc.getAsJsonArray("recommendations")?.mapNotNull { el ->
                val r = el.asJsonObject
                val title = r.get("series_name")?.takeIf { !it.isJsonNull }?.asString
                    ?: return@mapNotNull null
                val url = r.get("series_url")?.takeIf { !it.isJsonNull }?.asString
                    ?: return@mapNotNull null
                val cover = r.getAsJsonObject("series_image")
                    ?.getAsJsonObject("url")
                    ?.get("thumb")?.takeIf { !it.isJsonNull }?.asString ?: ""
                BookResult(title = title.removeNovelTag(), url = url, coverImageUrl = cover)
            } ?: emptyList()

            val authors = doc.getAsJsonArray("authors")?.mapNotNull { el ->
                val a = el.asJsonObject
                val name = a.get("name")?.takeIf { !it.isJsonNull }?.asString ?: return@mapNotNull null
                val url = a.get("url")?.takeIf { !it.isJsonNull }?.asString
                DatabaseInterface.AuthorMetadata(name = name, url = url)
            } ?: emptyList()

            val genres = doc.getAsJsonArray("genres")?.mapNotNull { el ->
                val g = el.asJsonObject.get("genre")?.takeIf { !it.isJsonNull }?.asString
                    ?: return@mapNotNull null
                SearchGenre(genreName = g, id = g)
            } ?: emptyList()

            val tags = doc.getAsJsonArray("categories")?.mapNotNull { el ->
                el.asJsonObject.get("category")?.takeIf { !it.isJsonNull }?.asString?.ifBlank { null }
            } ?: emptyList()

            val alternativeTitles = doc.getAsJsonArray("associated")?.mapNotNull { el ->
                el.asJsonObject.get("title")?.takeIf { !it.isJsonNull }?.asString?.ifBlank { null }
            } ?: emptyList()

            val coverImageUrl = doc.getAsJsonObject("image")
                ?.getAsJsonObject("url")
                ?.get("original")?.takeIf { !it.isJsonNull }?.asString

            DatabaseInterface.BookData(
                title = (doc.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "").removeNovelTag(),
                description = doc.get("description")?.takeIf { !it.isJsonNull }?.asString ?: "",
                alternativeTitles = alternativeTitles,
                relatedBooks = relatedBooks,
                similarRecommended = similarRecommended,
                bookType = doc.get("type")?.takeIf { !it.isJsonNull }?.asString ?: "",
                genres = genres,
                tags = tags,
                authors = authors,
                coverImageUrl = coverImageUrl
            ).let(::Success)
        }
    }
}