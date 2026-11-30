package my.noveldokusha.scraper.sources

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import my.noveldokusha.core.LanguageCode
import my.noveldokusha.core.PagedList
import my.noveldokusha.core.Response
import my.noveldokusha.network.NetworkClient
import my.noveldokusha.network.getRequest
import my.noveldokusha.network.postJson
import my.noveldokusha.network.postRequest
import my.noveldokusha.network.toDocument
import my.noveldokusha.network.toJson
import my.noveldokusha.network.tryConnect
import my.noveldokusha.scraper.R
import my.noveldokusha.scraper.SourceInterface
import my.noveldokusha.scraper.TextExtractor
import my.noveldokusha.scraper.domain.BookResult
import my.noveldokusha.scraper.domain.ChapterResult
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Novel main page (chapter list) example:
 * https://wtr-lab.com/en/novel/119088/fourth-calamity-magic-academy
 * Chapter url example:
 * https://wtr-lab.com/en/novel/119088/fourth-calamity-magic-academy/chapter-1
 */
class WtrLab(
    private val networkClient: NetworkClient
) : SourceInterface.Catalog {
    override val id = "wtrlab"
    override val nameStrId = R.string.source_name_wtrlab
    override val baseUrl = "https://wtr-lab.com/"
    override val catalogUrl = "https://wtr-lab.com/en/novel-list"
    override val language = LanguageCode.ENGLISH

    private fun extractNextData(doc: Document): JsonObject? {
        val raw = doc.selectFirst("script#__NEXT_DATA__")?.html() ?: return null
        return runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
    }

    private fun decryptContent(encrypted: String): String {
        val isArr = encrypted.startsWith("arr:")
        val payload = when {
            isArr -> encrypted.removePrefix("arr:")
            encrypted.startsWith("str:") -> encrypted.removePrefix("str:")
            else -> return encrypted
        }
        val parts = payload.split(":")
        if (parts.size != 3) return ""
        val decoder = Base64.getDecoder()
        val iv = decoder.decode(parts[0])
        val tag = decoder.decode(parts[1])
        val ct = decoder.decode(parts[2])
        val combined = ByteArray(ct.size + tag.size)
        System.arraycopy(ct, 0, combined, 0, ct.size)
        System.arraycopy(tag, 0, combined, ct.size, tag.size)
        val keyBytes = "IJAFUUxjM25hyzL2AZrn0wl7cESED6Ru".toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(tag.size * 8, iv))
        val plain = String(cipher.doFinal(combined), Charsets.UTF_8)
        return if (isArr) {
            val arr = JsonParser.parseString(plain).asJsonArray
            val html = arr.joinToString("") { "<p>${it.asString}</p>" }
            TextExtractor.get(Jsoup.parseBodyFragment(html).body()).trim()
        } else {
            TextExtractor.get(Jsoup.parseBodyFragment(plain).body()).trim()
        }
    }

    override suspend fun getChapterTitle(doc: Document): String? =
        withContext(Dispatchers.Default) {
            val serie = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("serie")
            val chTitle = serie?.getAsJsonObject("chapter")
                ?.get("title")?.takeIf { !it.isJsonNull }?.asString
            chTitle ?: doc.selectFirst(".chapter-title, .reader-title, h2, h1")?.text()
        }

    private fun applyGlossary(text: String, terms: List<String>): String {
        if (terms.isEmpty() || !text.contains("※")) return text
        return Regex("""※(\d+)⛬""").replace(text) { m ->
            val idx = m.groupValues[1].toIntOrNull()
            if (idx != null && idx in terms.indices) terms[idx] else m.value
        }
    }

    override suspend fun getChapterText(doc: Document): String = withContext(Dispatchers.Default) {
        val nextJson = extractNextData(doc)
        val serie = nextJson?.getAsJsonObject("props")
            ?.getAsJsonObject("pageProps")
            ?.getAsJsonObject("serie")
        val rawId = serie?.getAsJsonObject("serie_data")?.get("raw_id")?.takeIf { !it.isJsonNull }?.asInt
            ?: serie?.getAsJsonObject("chapter")?.get("raw_id")?.takeIf { !it.isJsonNull }?.asInt
            ?: Regex("\"raw_id\":(\\d+)").find(doc.selectFirst("script#__NEXT_DATA__")?.html() ?: "")?.groupValues?.get(1)?.toIntOrNull()
        val chapterNo = serie?.getAsJsonObject("chapter")?.get("order")?.takeIf { !it.isJsonNull }?.asInt
            ?: Regex("/chapter-(\\d+)").find(doc.location())?.groupValues?.get(1)?.toIntOrNull()
        val defaultService = serie?.get("default_service")?.takeIf { !it.isJsonNull }?.asString ?: "ai"

        if (rawId != null && chapterNo != null) {
            try {
                val apiUrl = "${baseUrl}api/reader/get"
                val jsonPayload = JsonObject().apply {
                    addProperty("language", "en")
                    addProperty("raw_id", rawId)
                    addProperty("chapter_no", chapterNo)
                    addProperty("translate", defaultService)
                }.toString()

                val request = postRequest(apiUrl)
                    .addHeader("Content-Type", "application/json")
                    .postJson(jsonPayload)

                val jsonResponse = networkClient.call(request).toJson().asJsonObject
                val contentUrl = jsonResponse.get("content_url")?.takeIf { !it.isJsonNull }?.asString
                val innerData = if (!contentUrl.isNullOrBlank()) {
                    val fullUrl = if (contentUrl.startsWith("http")) contentUrl else "${baseUrl.trimEnd('/')}$contentUrl"
                    networkClient.call(getRequest(fullUrl)).toJson().asJsonObject
                        .getAsJsonObject("data")
                        ?.getAsJsonObject("data")
                } else {
                    jsonResponse.getAsJsonObject("data")
                        ?.getAsJsonObject("data")
                }

                val terms = innerData?.getAsJsonObject("glossary_data")
                    ?.getAsJsonArray("terms")
                    ?.mapNotNull { entry ->
                        if (entry.isJsonArray && entry.asJsonArray.size() > 0 && !entry.asJsonArray[0].isJsonNull) {
                            entry.asJsonArray[0].asString
                        } else null
                    } ?: emptyList()

                val dataNode = innerData?.get("body")
                if (dataNode != null && !dataNode.isJsonNull) {
                    if (dataNode.isJsonArray) {
                        val html = dataNode.asJsonArray.joinToString("") { "<p>${applyGlossary(it.asString, terms)}</p>" }
                        return@withContext TextExtractor.get(Jsoup.parseBodyFragment(html).body()).trim()
                    } else if (dataNode.isJsonPrimitive && dataNode.asJsonPrimitive.isString) {
                        val decrypted = applyGlossary(decryptContent(dataNode.asString), terms)
                        if (decrypted.isNotBlank()) return@withContext decrypted
                    }
                }
            } catch (_: Exception) {
                // Fallback to basic extraction
            }
        }

        doc.selectFirst(".chapter-content, .reading-content, #reader-content")?.let { element ->
            element.select("script, style, ins, .ads").remove()
            TextExtractor.get(element).trim()
        } ?: ""
    }

    override suspend fun getBookCoverImageUrl(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val fromJson = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("serie")
                ?.getAsJsonObject("serie_data")
                ?.getAsJsonObject("data")
                ?.get("image")?.takeIf { !it.isJsonNull }?.asString
            fromJson ?: doc.selectFirst(".novel-cover img, .book-cover img")?.attr("abs:src")
        }
    }

    override suspend fun getBookDescription(
        bookUrl: String
    ): Response<String?> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val fromJson = extractNextData(doc)
                ?.getAsJsonObject("props")
                ?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("serie")
                ?.getAsJsonObject("serie_data")
                ?.getAsJsonObject("data")
                ?.get("description")?.takeIf { !it.isJsonNull }?.asString
            fromJson ?: doc.selectFirst(".description, .novel-synopsis, .novel-description")?.text()
        }
    }

    override suspend fun getChapterList(
        bookUrl: String
    ): Response<List<ChapterResult>> = withContext(Dispatchers.Default) {
        tryConnect {
            val doc = networkClient.get(bookUrl).toDocument()
            val nextData = doc.selectFirst("script#__NEXT_DATA__")?.html() ?: return@tryConnect emptyList()
            
            // Extract raw_id and chapter_count
            val rawIdMatch = Regex("\"raw_id\":(\\d+)").find(nextData)
            val chapterCountMatch = Regex("\"chapter_count\":(\\d+)").find(nextData)
            val slugMatch = Regex("\"slug\":\"([^\"]+)\"").find(nextData)
            
            if (rawIdMatch != null && chapterCountMatch != null && slugMatch != null) {
                val rawId = rawIdMatch.groupValues[1]
                val chapterCount = chapterCountMatch.groupValues[1].toInt()
                val slug = slugMatch.groupValues[1]
                
                (1..chapterCount).map { chapterNo ->
                    ChapterResult(
                        title = "Chapter $chapterNo",
                        url = "${baseUrl}en/novel/$rawId/$slug/chapter-$chapterNo"
                    )
                }
            } else {
                // Try fallback extraction from page
                doc.select(".chapter-list a, .table-of-contents a").map {
                    ChapterResult(
                        title = it.text(),
                        url = it.attr("abs:href")
                    )
                }
            }
        }
    }

    override suspend fun getCatalogList(
        index: Int
    ): Response<PagedList<BookResult>> = withContext(Dispatchers.Default) {
        tryConnect("index=$index") {
            val page = index + 1
            val url = "${catalogUrl}?page=$page"

            val doc = networkClient.get(url).toDocument()
            val books = mutableListOf<BookResult>()

            val nextData = doc.selectFirst("script#__NEXT_DATA__")?.html()
            if (nextData != null) {
                val root = JsonParser.parseString(nextData).asJsonObject
                val seriesArray = root.getAsJsonObject("props")
                    ?.getAsJsonObject("pageProps")
                    ?.getAsJsonArray("series")

                seriesArray?.forEach { item ->
                    try {
                        val novel = item.asJsonObject
                        val data = novel.getAsJsonObject("data") ?: return@forEach
                        val rawId = novel.get("raw_id")?.takeIf { !it.isJsonNull }?.asInt
                            ?: novel.get("id")?.takeIf { !it.isJsonNull }?.asInt
                            ?: return@forEach
                        val slug = novel.get("slug")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
                        val title = data.get("title")?.takeIf { !it.isJsonNull }?.asString ?: return@forEach
                        val author = data.get("author")?.takeIf { !it.isJsonNull }?.asString ?: ""
                        val image = data.get("image")?.takeIf { !it.isJsonNull }?.asString ?: ""
                        val status = if (novel.get("status")?.takeIf { !it.isJsonNull }?.asInt == 1) "Completed" else "Ongoing"

                        books.add(
                            BookResult(
                                title = title,
                                url = "${baseUrl}en/novel/$rawId/$slug",
                                coverImageUrl = image,
                                description = if (author.isNotBlank()) "Author: $author | Status: $status" else ""
                            )
                        )
                    } catch (_: Exception) {
                    }
                }
            }

            // Fallback to HTML parsing if NEXT_DATA failed
            if (books.isEmpty()) {
                doc.select(".novel-item, .book-item, .library-card, .novel-card").forEach {
                    val link = it.selectFirst("a[href*=\"/novel/\"], a[href*=\"/serie-\"]") ?: return@forEach
                    val title = it.selectFirst(".title, .book-title, .novel-title")?.text() ?: link.text()
                    val bookCover = it.selectFirst("img[src]")?.attr("abs:src") ?: ""

                    books.add(
                        BookResult(
                            title = title,
                            url = link.attr("abs:href"),
                            coverImageUrl = bookCover
                        )
                    )
                }
            }

            PagedList(
                list = books.distinctBy { it.url },
                index = index,
                isLastPage = books.isEmpty() || doc.selectFirst(".pagination .next, a[rel=next], a[href*='page=${page + 1}']") == null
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

            val jsonPayload = JsonObject().apply {
                addProperty("text", input)
            }.toString()
            
            val request = postRequest("${baseUrl}api/search")
                .addHeader("Content-Type", "application/json")
                .postJson(jsonPayload)

            val jsonResponse = networkClient.call(request).toJson()
            val dataArray = jsonResponse.asJsonObject.getAsJsonArray("data")
            
            val books = mutableListOf<BookResult>()
            dataArray?.forEach { item ->
                try {
                    val novel = item.asJsonObject
                    val data = novel.getAsJsonObject("data") ?: return@forEach
                    val rawId = novel.get("raw_id")?.takeIf { !it.isJsonNull }?.asInt
                        ?: novel.get("id")?.takeIf { !it.isJsonNull }?.asInt
                        ?: return@forEach
                    val slug = novel.get("slug")?.takeIf { !it.isJsonNull }?.asString ?: ""
                    val title = data.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "Unknown"
                    val author = data.get("author")?.takeIf { !it.isJsonNull }?.asString ?: "Unknown"
                    val status = if (novel.get("status")?.takeIf { !it.isJsonNull }?.asInt == 1) "Completed" else "Ongoing"
                    
                    books.add(
                        BookResult(
                            title = title,
                            url = "${baseUrl}en/novel/$rawId/$slug",
                            coverImageUrl = data.get("image")?.takeIf { !it.isJsonNull }?.asString ?: "",
                            description = "Author: $author | Status: $status"
                        )
                    )
                } catch (e: Exception) {
                    // Skip invalid entries
                }
            }

            PagedList(
                list = books,
                index = index,
                isLastPage = true
            )
        }
    }
}
