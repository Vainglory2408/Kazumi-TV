package tv.kazumi

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import android.widget.ImageView
import androidx.core.graphics.scale
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray.strings() = (0 until length()).map { optString(it) }
fun JSONObject.str(key: String, fallback: String = "") =
    if (isNull(key)) fallback else optString(key).ifBlank { fallback }
fun JSONObject.fields() = keys().asSequence().associateWith { str(it) }
fun String.encoded(): String = Uri.encode(this)
fun String.webUrl(): String {
    val parsed = Uri.parse(this)
    require(parsed.scheme in listOf("http", "https") && !parsed.host.isNullOrBlank() && parsed.userInfo == null)
    return this
}
fun String.resolved(base: String) = URL(URL(base), trim()).toString().webUrl()

const val AGENT = "KazumiTV/1.0 (Android TV; https://github.com/Predidit/Kazumi)"
const val BROWSER = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/118.0.0.0 Mobile Safari/537.36"

class Status(val code: Int, val reason: String? = null) : IOException("HTTP $code")
fun Throwable.isTransientRequest() = this is IOException &&
    (this !is Status || code == 408 || code == 429 || code >= 500)
fun Throwable.hint() = when (this) {
    is Status -> "HTTP $code"
    is java.net.SocketTimeoutException -> "连接超时"
    is IOException -> "网络连接失败"
    else -> "数据或配置无效"
}

object Net {
    fun bytes(url: String, headers: Map<String, String> = emptyMap(), body: String? = null,
              method: String = if (body == null) "GET" else "POST", max: Int = 8 * 1024 * 1024,
              timeout: Int = 8000, charset: (Charset) -> Unit = {}): ByteArray {
        val conn = URL(url.webUrl()).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeout
            conn.readTimeout = timeout + if (timeout == 8000) 5000 else 1500
            conn.instanceFollowRedirects = headers.keys.none {
                it.equals("Authorization", true) || it.startsWith("X-App", true) || it.equals("Cookie", true)
            }
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", AGENT)
            if (body != null) conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            if (conn.responseCode !in 200..299) throw Status(conn.responseCode, conn.getHeaderField("X-Error-Message"))
            conn.contentType?.substringAfter("charset=", "")?.substringBefore(';')?.trim(' ', '"')
                ?.takeIf { it.isNotBlank() }?.let { runCatching { charset(Charset.forName(it)) } }
            return conn.inputStream.use { input ->
                val buffer = ByteArray(16384)
                val out = ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size() + n > max) throw IOException("Response size")
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        } finally { conn.disconnect() }
    }

    fun text(url: String, headers: Map<String, String> = emptyMap(), body: String? = null,
             max: Int = 8 * 1024 * 1024, timeout: Int = 8000): String {
        var encoding = Charsets.UTF_8
        return bytes(url, headers, body, max = max, timeout = timeout, charset = { encoding = it }).toString(encoding)
            .removePrefix("\uFEFF")
    }
}

class Covers(private val tv: MainActivity, private val scope: CoroutineScope) {
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 12).coerceAtMost(16L * 1024 * 1024).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val slots = Semaphore(3)
    private class Binding(val url: String, var job: Job? = null)

    // Only public Bangumi covers may use the image mirror. Never forward arbitrary URLs.
    private fun locations(url: String): List<String> {
        val uri = Uri.parse(url)
        if (uri.host != "lain.bgm.tv" || uri.userInfo != null || uri.port != -1 ||
            !uri.path.orEmpty().contains("/pic/cover/")) return listOf(url)
        val path = "lain.bgm.tv" + uri.encodedPath
        return listOf("https://wsrv.nl/?url=" + path.encoded(), "https://$path")
    }

    private suspend fun fetch(url: String): Bitmap? {
        val candidates = locations(url)
        for (location in candidates) {
            currentCoroutineContext().ensureActive()
            try {
                val bytes = Net.bytes(location, max = 3 * 1024 * 1024, timeout = 4000)
                val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opt)
                if (opt.outWidth < 1 || opt.outHeight < 1) continue
                while (opt.outWidth / opt.inSampleSize > tv.dp(300) ||
                    opt.outHeight / opt.inSampleSize > tv.dp(460)) opt.inSampleSize *= 2
                opt.inJustDecodeBounds = false
                opt.inPreferredConfig = Bitmap.Config.RGB_565
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opt)?.let { return it }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* The next candidate can still serve this cover. */ }
        }
        return null
    }

    fun bind(image: ImageView, url: String, onLoaded: ((Bitmap) -> Unit)? = null) {
        val previous = image.tag as? Binding
        if (previous?.url == url && (previous.job?.isActive == true || image.drawable != null)) return
        previous?.job?.cancel()
        val binding = Binding(url)
        image.tag = binding
        val cached = cache.get(url)
        image.setImageBitmap(cached)
        if (cached != null) { onLoaded?.invoke(cached); return }
        if (url.isBlank()) return
        binding.job = scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                slots.withPermit {
                    cache.get(url) ?: fetch(url)?.also { cache.put(url, it) }
                }
            }
            if (isActive && image.tag === binding && bitmap != null) {
                image.setImageBitmap(bitmap)
                onLoaded?.invoke(bitmap)
            }
        }
    }
}

// Blur a thumbnail off the UI thread. Keep the shared cover bitmap untouched.
suspend fun Bitmap.posterBackdrop(): Bitmap = withContext(Dispatchers.Default) {
    val w = 80
    val h = (height.toLong() * w / width).coerceIn(40, 144).toInt()
    val small = this@posterBackdrop.scale(w, h)
    val pixels = IntArray(w * h)
    val temp = IntArray(pixels.size)
    small.getPixels(pixels, 0, w, 0, 0, w, h)
    fun blur(src: IntArray, dest: IntArray, horizontal: Boolean) {
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0
            var g = 0
            var b = 0
            for (d in -4..4) {
                val color = if (horizontal) src[y * w + (x + d).coerceIn(0, w - 1)]
                    else src[(y + d).coerceIn(0, h - 1) * w + x]
                r += color shr 16 and 255
                g += color shr 8 and 255
                b += color and 255
            }
            dest[y * w + x] = android.graphics.Color.rgb(r / 9, g / 9, b / 9)
        }
    }
    repeat(2) { blur(pixels, temp, true); blur(temp, pixels, false) }
    Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
}

data class Subject(val id: Int, val title: String, val original: String, val summary: String,
                   val date: String, val score: String, val image: String, val tags: List<String>) {
    fun json(): JSONObject = JSONObject().put("id", id).put("nameCn", title).put("name", original)
        .put("summary", summary).put("airDate", date).put("ratingScore", score.toDoubleOrNull() ?: 0.0)
        .put("type", 2).put("images", JSONObject().put("medium", image))
        .put("tags", JSONArray(tags.map { JSONObject().put("name", it).put("count", 0).put("total_cont", 0) }))

    companion object {
        fun from(obj: JSONObject): Subject {
            val images = obj.optJSONObject("images")
            val pic = listOf("medium","common","large","small").firstNotNullOfOrNull {
                images?.str(it)?.takeIf(String::isNotEmpty)
            } ?: obj.str("image")
            val name = obj.str("name")
            val title = obj.str("name_cn", obj.str("nameCN", obj.str("nameCn", name)))
            val score = obj.optJSONObject("rating")?.str("score") ?: obj.str("ratingScore")
            return Subject(obj.getInt("id"), title, name, obj.str("summary"),
                obj.str("date", obj.str("airDate", obj.optJSONObject("airtime")?.str("date").orEmpty())),
                score, if (pic.startsWith("//")) "https:$pic" else pic,
                obj.optJSONArray("tags")?.objects()?.map { it.str("name") }?.filter(String::isNotBlank)
                    ?.distinct()?.take(24).orEmpty())
        }
    }
}

data class CollectionItem(val subject: Subject, val type: Int)
data class CollectionPage(val items: List<CollectionItem>, val count: Int, val more: Boolean)

object Bangumi {
    private const val PUBLIC = "https://api.bgmapi.com/v0"
    private const val NEXT = "https://next.bgm.tv"
    const val ACCOUNT = "https://api.bgm.tv/v0"
    private fun request(path: String, body: String? = null): JSONObject {
        return try { JSONObject(Net.text(PUBLIC + path, body = body)) }
        catch (_: Exception) { JSONObject(Net.text(ACCOUNT + path, body = body)) }
    }
    fun detail(id: Int) = Subject.from(request("/subjects/$id"))

    private fun readCalendar(url: String): List<List<Subject>> {
        val raw = JSONTokener(Net.text(url, timeout = 4500)).nextValue()
        val entries = when (raw) {
            is JSONObject -> (1..7).map { day -> raw.optJSONArray(day.toString())?.objects().orEmpty() }
            is JSONArray -> {
                val byDay = raw.objects().associateBy { it.optJSONObject("weekday")?.optInt("id", 0) ?: 0 }
                (1..7).map { day -> byDay[day]?.optJSONArray("items")?.objects().orEmpty() }
            }
            else -> throw IllegalStateException("Invalid calendar response")
        }
        return entries.map { rows ->
            rows.mapNotNull { row ->
                val item = row.optJSONObject("subject") ?: row
                if (item.optInt("id") <= 0) null else runCatching { Subject.from(item) }.getOrNull()
            }.filter { it.title.isNotBlank() }.distinctBy { it.id }
        }.also { days -> require(days.any { it.isNotEmpty() }) }
    }

    suspend fun calendar(): List<List<Subject>> {
        val sources = listOf("$NEXT/p1/calendar", "https://api.bgm.tv/calendar",
            "https://api.bgmapi.com/calendar", "https://api.kazumi.fyi/p1/calendar")
        for (url in sources.dropLast(1)) {
            currentCoroutineContext().ensureActive()
            try {
                return readCalendar(url)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { continue }
        }
        currentCoroutineContext().ensureActive()
        return readCalendar(sources.last())
    }

    suspend fun seasonCalendar(start: String, end: String): List<List<Subject>> {
        require(start.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) && end.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        try {
            return readCalendar("https://api.kazumi.fyi/kazumi/v1/calendar/season?start=$start&end=$end")
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Fall back to grouping search results by premiere date. */ }
        val days = List(7) { mutableListOf<Subject>() }
        val seen = mutableSetOf<Int>()
        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { isLenient = false }
        var offset = 0
        val limit = 20
        val filter = JSONObject().put("type", JSONArray().put(2))
            .put("tag", JSONArray().put("日本"))
            .put("air_date", JSONArray().put(">=$start").put("<$end"))
            .put("nsfw", true)
        val body = JSONObject().put("keyword", "").put("sort", "heat").put("filter", filter).toString()
        while (offset < 1000) {
            currentCoroutineContext().ensureActive()
            val response = request("/search/subjects?limit=$limit&offset=$offset", body)
            val data = response.getJSONArray("data")
            val before = seen.size
            for (row in data.objects()) {
                val item = row.optJSONObject("subject") ?: row
                val id = item.optInt("id")
                if (id <= 0 || !seen.add(id)) continue
                val subject = runCatching { Subject.from(item) }.getOrNull() ?: continue
                val weekday = runCatching {
                    val date = dateFormat.parse(subject.date) ?: return@runCatching null
                    (Calendar.getInstance().apply { time = date }.get(Calendar.DAY_OF_WEEK) + 5) % 7
                }.getOrNull() ?: continue
                days[weekday].add(subject)
            }
            offset += data.length()
            val total = response.optInt("total", -1)
            if (seen.size == before || total >= 0 && offset >= total || data.length() < limit) break
        }
        require(offset == 0 || days.any { it.isNotEmpty() })
        return days
    }

    fun collections(username: String, token: String, offset: Int, limit: Int = 50): CollectionPage {
        require(username.isNotBlank() && offset >= 0 && limit in 1..50)
        val url = "$ACCOUNT/users/${username.encoded()}/collections?subject_type=2&limit=$limit&offset=$offset"
        val response = JSONObject(Net.text(url, mapOf("Authorization" to "Bearer $token")))
        val data = response.getJSONArray("data")
        val items = data.objects().mapNotNull { row ->
            val type = row.optInt("type")
            val subject = row.optJSONObject("subject")
            if (type !in 1..5 || subject == null || subject.optInt("id", row.optInt("subject_id")) <= 0) null
            else runCatching { CollectionItem(Subject.from(subject), type) }.getOrNull()
        }
        val total = response.optInt("total", -1)
        return CollectionPage(items, data.length(), if (total >= 0) offset + data.length() < total
            else data.length() == limit)
    }

    enum class Feed { POPULAR, TRENDING, SEARCH }
    data class Page(val items: List<Subject>, val count: Int, val more: Boolean, val feed: Feed)

    private fun parse(raw: Any, offset: Int, feed: Feed): Page {
        val data = if (raw is JSONArray) raw else (raw as JSONObject).getJSONArray("data")
        val items = data.objects().mapNotNull { row ->
            val item = row.optJSONObject("subject") ?: row
            if (item.optInt("id") <= 0) null else Subject.from(item)
        }
        require(items.isNotEmpty() || data.length() == 0)
        val total = (raw as? JSONObject)?.optInt("total", -1) ?: -1
        return Page(items, data.length(), data.length() > 0 && (total < 0 || offset + data.length() < total), feed)
    }

    suspend fun page(input: String?, offset: Int, limit: Int, feed: Feed?): Page {
        val params = "limit=$limit&offset=$offset"
        // A given offset belongs to one ordering. Pin the provider once the first page succeeds.
        if (input == null && feed != Feed.SEARCH) {
            for ((provider, url) in listOf(
                Feed.POPULAR to "https://api.kazumi.fyi/kazumi/v1/popular/subjects?$params",
                Feed.TRENDING to "https://next.bgm.tv/p1/trending/subjects?type=2&$params"
            )) {
                if (feed != null && provider != feed) continue
                try {
                    val text = try {
                        Net.text(url, timeout = 4500)
                    } catch (e: IOException) {
                        if (!e.isTransientRequest()) throw e
                        delay(700)
                        Net.text(url, timeout = 6500)
                    }
                    val page = parse(JSONTokener(text).nextValue(), offset, provider)
                    if (page.count > 0 || offset > 0) return page
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (feed != null) throw e }
            }
        }
        val query = input.orEmpty().trim()
        Regex("""(?i)id:(\d+)""").matchEntire(query)?.let {
            return Page(listOf(detail(it.groupValues[1].toInt())), 1, false, Feed.SEARCH)
        }
        val tags = JSONArray()
        val keyword = Regex("""(?i)(?:^|\s)tag:("[^"]+"|\S+)""").replace(query) {
            tags.put(it.groupValues[1].trim('"'))
            " "
        }.trim()
        val filter = JSONObject().put("type", JSONArray().put(2)).put("tag", tags).put("nsfw", false)
            .put("rank", JSONArray().put(">=0").put("<=99999"))
        val body = JSONObject().put("keyword", keyword).put("sort", "heat").put("filter", filter)
        return parse(request("/search/subjects?$params", body.toString()), offset, Feed.SEARCH)
    }
}
