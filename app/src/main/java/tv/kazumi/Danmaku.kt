package tv.kazumi

import android.util.Base64
import android.util.Xml
import android.view.View
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.security.MessageDigest

private const val DANDAN = "https://api.dandanplay.net"

private class DanIssue(val hint: String, val authorization: Boolean = false) : Exception()
private fun Throwable.danHint() = (this as? DanIssue)?.hint ?: hint()
private fun official(server: String) = android.net.Uri.parse(server).host.equals("api.dandanplay.net", true)

private class DanApi(private val tv: MainActivity) {
    fun get(path: String, params: String = ""): JSONObject {
        val config = JSONObject(tv.sync.vault.read("dan").ifBlank { "{}" })
        val base = config.str("server", DANDAN)
        val id = config.str("id")
        val secret = config.str("secret")
        if (official(base) && (id.isBlank() || secret.isBlank()))
            throw DanIssue("弹弹play 需要授权，可扫码传本集弹幕", true)
        val headers = if (id.isNotEmpty() && secret.isNotEmpty()) {
            val timestamp = System.currentTimeMillis() / 1000
            val requestPath = android.net.Uri.parse(base + path).encodedPath ?: path
            val data = "$id$timestamp$requestPath$secret"
            val digest = MessageDigest.getInstance("SHA-256").digest(data.toByteArray())
            mapOf("X-Auth" to "1", "X-AppId" to id, "X-Timestamp" to "$timestamp",
                "X-Signature" to Base64.encodeToString(digest, Base64.NO_WRAP))
        } else emptyMap()
        val result = try {
            JSONObject(Net.text(base + path + params, headers))
        } catch (e: Status) {
            if (e.code != 401 && e.code != 403) throw e
            val hint = when (e.reason) {
                "Invalid Timestamp" -> "请校准电视日期和时间"
                "Missing Authentication Headers" -> "请配置弹幕服务授权"
                "Invalid AppId", "Invalid AppSecret", "Invalid Signature" -> "请核对弹幕应用 ID 和密钥"
                else -> "服务拒绝访问，请检查授权或更换服务"
            }
            throw DanIssue(hint, true)
        }
        if (!result.optBoolean("success", true)) throw DanIssue("弹幕服务返回失败，请检查匹配结果")
        return result
    }

    fun episodes(id: Long): List<JSONObject> = get("/api/v2/bangumi/$id")
        .getJSONObject("bangumi").getJSONArray("episodes").objects()

    fun match(subject: Subject, number: Int): Long {
        val bangumi = get("/api/v2/bangumi/bgmtv/${subject.id}").getJSONObject("bangumi")
        val id = bangumi.getLong("animeId")
        require(id > 0)
        val episodes = bangumi.optJSONArray("episodes")?.objects().orEmpty()
        val standard = id * 10000 + number
        if (episodes.isEmpty()) return standard
        val match = episodes.firstOrNull { it.optLong("episodeId") == standard }
            ?: episodes.firstOrNull { it.optInt("episodeNumber", -1) == number }
            ?: episodes.getOrNull(number - 1)
        return match?.getLong("episodeId") ?: error("No match")
    }

    fun comments(id: Long): List<Comment> {
        val result = get("/api/v2/comment/$id", "?withRelated=true&chConvert=1")
        return decode(result.getJSONArray("comments"))
    }

    private fun decode(data: JSONArray): List<Comment> = buildList {
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            parse(obj.str("p"), obj.str("m"), false)?.let { add(it) }
            if (size == 40000) break
        }
    }

    fun external(raw: String): List<Comment> {
        val data = raw.removePrefix("\uFEFF").trimStart()
        if (data.startsWith("{")) return decode(JSONObject(data).getJSONArray("comments"))
        if (data.startsWith("[")) return decode(JSONArray(data))
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(data.reader())
        return buildList {
            while (parser.next() != XmlPullParser.END_DOCUMENT && size < 40000) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "d") {
                    val attr = parser.getAttributeValue(null, "p") ?: continue
                    parse(attr, parser.nextText(), true)?.let { add(it) }
                }
            }
        }
    }

    private fun parse(param: String, message: String, xml: Boolean): Comment? {
        val parts = param.split(',', limit = 5)
        val seconds = parts.firstOrNull()?.toDoubleOrNull()?.takeIf { it in 0.0..86400.0 } ?: return null
        val mode = parts.getOrNull(1)?.toIntOrNull() ?: return null
        if (mode !in 1..5 || message.isBlank()) return null
        val color = parts.getOrNull(if (xml) 3 else 2)?.toIntOrNull() ?: 0xffffff
        return Comment((seconds * 1000).toLong(), if (mode < 4) 1 else mode,
            color or 0xff000000.toInt(), message.trim().take(100).replace('\n', ' '))
    }
}

fun Screen.configureDan(onSaved: () -> Unit) {
    val vault = tv.sync.vault
    val saved = runCatching { JSONObject(vault.read("dan")) }.getOrNull()
    form("弹幕服务", listOf("HTTPS 根地址（弹弹play 官方需要授权）" to (saved?.str("server", DANDAN) ?: DANDAN),
        "应用 ID（免签兼容服务可留空）" to saved?.str("id").orEmpty(),
        "应用密钥（地址和 ID 未变时留空保留原值）" to ""), setOf(2)) { fields ->
        val url = fields[0].trim().trimEnd('/').ifBlank { DANDAN }
        val id = fields[1].trim()
        val secret = fields[2].trim().ifBlank {
            if (id.isNotEmpty() && saved?.str("server") == url && saved.str("id") == id) saved.str("secret") else ""
        }
        if (official(url) && (id.isBlank() || secret.isBlank())) {
            tv.toast("弹弹play 需要应用 ID 和密钥。也可在播放时扫码发送本集弹幕")
            return@form
        }
        if (!url.startsWith("https://") || runCatching { url.webUrl() }.isFailure ||
            '?' in url || '#' in url || id.isEmpty() != secret.isEmpty()) {
            tv.toast("请填写 HTTPS 根地址，应用 ID 和密钥需成对填写")
            return@form
        }
        try {
            vault.save("dan", JSONObject().put("server", url).put("id", id).put("secret", secret).toString())
            onSaved()
        } catch (_: Exception) { tv.toast("系统密钥存储不可用") }
    }
}

class Danmaku(private val screen: Playback, private val subject: Subject, clock: () -> Long, running: () -> Boolean) {
    private val tv = screen.tv
    private val prefs = tv.prefs
    private val api = DanApi(tv)
    val layer = DanmakuView(tv, clock, running)
    val enabled get() = prefs.getBoolean("dan.enabled", true)
    var needsAuth = false
        private set
    private var status = ""
    private var number = 1
    private var request: Job? = null
    private var menuJob: Job? = null
    private var generation = 0
    private var external: String? = null
    private var phoneFile: String? = null
    private val matchKey get() = "dan.match.${subject.id}.$number"

    fun load(index: Int, title: String) {
        val parsed = Regex("""^(?:第|EP)?\s*0*(\d{1,4})(?:\s*[话話集期])?$""", RegexOption.IGNORE_CASE)
            .matchEntire(title.trim())?.groupValues?.get(1)?.toIntOrNull()
        number = parsed?.takeIf { it > 0 } ?: index + 1
        external = null
        phoneFile = null
        menuJob?.cancel()
        reload()
    }

    private fun style() {
        layer.area = prefs.getInt("dan.area", 50)
        layer.size = prefs.getInt("dan.size", 18)
        layer.duration = prefs.getInt("dan.speed", 8) * 1000L
        layer.opacity = prefs.getInt("dan.alpha", 85)
        layer.shift = prefs.getInt("dan.shift.${subject.id}", 0) * 1000L
        layer.reset()
    }

    private fun reload() {
        val token = ++generation
        request?.cancel()
        layer.setComments(emptyList())
        layer.visibility = if (enabled) View.VISIBLE else View.GONE
        needsAuth = false
        if (!enabled) { status = "已关闭"; return }
        style()
        status = "正在匹配"
        val ep = number
        val custom = external
        val file = phoneFile
        val manual = prefs.getLong(matchKey, 0)
        request = screen.scope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    val messages = when {
                        file != null -> api.external(file)
                        custom != null -> api.external(Net.text(custom.webUrl()))
                        else -> api.comments(if (manual > 0L) manual else api.match(subject, ep))
                    }
                    val blocked = tv.library.filters()
                    messages.asSequence().filter { m -> blocked.none { m.text.contains(it, true) } }
                        .distinctBy { it.time / 2000 to it.text }.sortedBy { it.time }.toList()
                }
                if (token != generation) return@launch
                layer.setComments(data)
                status = if (data.isEmpty()) "未找到弹幕" else "${data.size} 条"
                if (file != null) tv.toast("本集弹幕  ·  $status")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (token != generation) return@launch
                needsAuth = (e as? DanIssue)?.authorization == true
                status = if (file != null) "弹幕文件格式不支持" else e.danHint()
                if (file != null) tv.toast(status)
            }
        }
    }

    private fun cycle(key: String, current: Int, choices: List<Int>) {
        val value = choices[(choices.indexOf(current) + 1) % choices.size]
        prefs.edit().putInt("dan.$key", value).apply()
        style()
        options(listOf("alpha", "size", "speed", "area").indexOf(key) + 3)
    }

    fun options(selected: Int = -1) {
        val labels = listOf(if (enabled) "关闭弹幕" else "开启弹幕", "手动匹配番剧与集数", "恢复本集自动匹配",
            "透明度   ${layer.opacity}%", "字号   ${layer.size}", "通过时间   ${layer.duration / 1000} 秒",
            "显示区域   ${layer.area}%", "时间偏移   ${layer.shift / 1000} 秒", "屏蔽词", "本集 XML / JSON 地址",
            "弹幕服务与授权", "扫码发送本集弹幕文件")
        screen.pick("第 $number 集   ·   $status", labels, if (needsAuth && selected < 0) 10 else selected) {
            when (it) {
                0 -> { prefs.edit().putBoolean("dan.enabled", !enabled).apply(); reload() }
                1 -> screen.form("手动匹配", listOf("番剧名" to subject.title), pinyin = setOf(0)) { search(it.first()) }
                2 -> { phoneFile = null; external = null; prefs.edit().remove(matchKey).apply(); reload() }
                3 -> cycle("alpha", layer.opacity, listOf(50, 70, 85, 100))
                4 -> cycle("size", layer.size, listOf(14, 16, 18, 21, 24))
                5 -> cycle("speed", (layer.duration / 1000).toInt(), listOf(5, 6, 8, 10, 12))
                6 -> cycle("area", layer.area, listOf(25, 50, 75, 100))
                7 -> screen.form("正数延后，负数提前", listOf("偏移秒数" to "${layer.shift / 1000}")) { data ->
                    val seconds = data.first().toIntOrNull()
                    if (seconds == null || seconds !in -600..600) tv.toast("支持 -600 至 600 秒")
                    else { prefs.edit().putInt("dan.shift.${subject.id}", seconds).apply(); style() }
                }
                8 -> screen.editFilters { reload() }
                9 -> screen.form("本集弹幕", listOf("弹幕文件地址" to "")) { data ->
                    phoneFile = null
                    external = data.first().trim().ifBlank { null }
                    prefs.edit().putBoolean("dan.enabled", true).apply()
                    reload()
                }
                10 -> screen.configureDan { phoneFile = null; external = null; reload() }
                11 -> {
                    val episode = screen.index
                    screen.receiveFromPhone(PhoneAction.COMMENTS) { text ->
                        if (screen.index != episode) return@receiveFromPhone
                        phoneFile = text
                        external = null
                        prefs.edit().putBoolean("dan.enabled", true).apply()
                        reload()
                    }
                }
            }
        }
    }

    private fun search(keyword: String) {
        if (keyword.isBlank()) return
        val key = matchKey
        menuJob?.cancel()
        menuJob = screen.scope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    api.get("/api/v2/search/episodes", "?anime=${keyword.trim().encoded()}&v2=true")
                        .getJSONArray("animes").objects()
                }
                if (entries.isEmpty()) { tv.toast("未找到匹配项"); return@launch }
                if (screen.modal) return@launch
                screen.pick("匹配番剧", entries.map { it.str("animeTitle") + "  " + it.str("typeDescription") }) { i ->
                    menuJob = screen.scope.launch {
                        try {
                            val list = withContext(Dispatchers.IO) { api.episodes(entries[i].getLong("animeId")) }
                            if (list.isEmpty()) tv.toast("没有可选择的集数")
                            if (!screen.modal) screen.pick("匹配集数", list.map { it.str("episodeTitle") },
                                (number - 1).coerceAtMost(list.lastIndex)) { n ->
                                external = null
                                phoneFile = null
                                prefs.edit().putLong(key, list[n].optLong("episodeId"))
                                    .putBoolean("dan.enabled", true).apply()
                                reload()
                            }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { tv.toast(e.danHint()) }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { tv.toast("弹幕查询失败  ·  " + e.danHint()) }
        }
    }
}
