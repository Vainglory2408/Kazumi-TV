package tv.kazumi

import android.content.Context
import android.widget.TextView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Watch(val key: String, val subject: Subject, val rule: String, val src: String, val page: String,
                 val road: Int, val episode: Int, val name: String, val time: Long, val position: Long,
                 val roadName: String, val categoryName: String, val localPage: Boolean)

// Store the latest event for each independent playback position, title, deletion and clear operation.
// Remote events are merged locally. Only this device's own events are published back to its change log.
class Library(context: Context) {
    private val data = context.getSharedPreferences("watch", Context.MODE_PRIVATE)
    private val shields = context.getSharedPreferences("shields", Context.MODE_PRIVATE)
    val device = data.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
        data.edit().putString("deviceId", it).apply()
    }
    val shieldId = device.replace("-", "")
    private fun key(rule: String, id: Int) = "$rule$id::online"
    private fun version(event: JSONObject) = event.str("_version").ifEmpty {
        event.getLong("updatedAt").toString().padStart(16, '0') + "|" + event.getString("eventId")
    }
    private fun get(slot: String): JSONObject? = data.getString(slot, null)?.let(::JSONObject)
    private fun versionAt(slot: String) = get(slot)?.let(::version).orEmpty()
    private fun visible(key: String, event: JSONObject) =
        version(event) > maxOf(versionAt("clear"), versionAt("delete:$key"))

    private fun local(op: String, key: String = ""): JSONObject {
        val seq = maxOf(System.currentTimeMillis(), data.getLong("seq", 0) + 1)
        data.edit().putLong("seq", seq).apply()
        return JSONObject().put("op", op).put("deviceId", device).put("seq", seq)
            .put("eventId", "$device:$seq").put("updatedAt", seq)
            .also { if (key.isNotEmpty()) it.put("entityKey", key) }
    }

    @Synchronized
    fun record(subject: Subject, rule: String, category: Category, road: Int, roadName: String,
               ep: Int, item: Episode, progress: Long) {
        val id = key(rule, subject.id)
        val event = local("upsertProgress", id).put("bangumiItem", subject.json())
            .put("adapterName", rule).put("episode", ep).put("road", road)
            .put("progressMs", progress).put("entryKind", "online").put("lastSrc", category.src)
            .put("categoryName", category.name).put("roadName", roadName)
            .put("lastWatchEpisodeName", item.name).put("episodePageUrl", item.url).put("carriesWatchState", true)
        merge(event)
    }

    @Synchronized
    fun remove(entry: Watch?) {
        merge(if (entry == null) local("clearAll") else local("deleteHistory", entry.key))
    }

    @Synchronized
    fun merge(event: JSONObject) {
        if (event.str("entryKind") == "offline") return
        val op = event.getString("op")
        val slot = when (op) {
            "clearAll" -> "clear"
            "deleteHistory" -> {
                val entity = event.getString("entityKey")
                if (entity.endsWith("::offline")) return
                "delete:" + entity.removeSuffix("::online") + "::online"
            }
            "upsertProgress", "upsertWatchState" -> {
                val key = key(event.getString("adapterName"), event.getJSONObject("bangumiItem").getInt("id"))
                val ep = event.getInt("episode")
                if (ep < 1) return
                if (op == "upsertProgress") {
                    store("episode:$ep:$key", event)
                    if (!event.optBoolean("carriesWatchState", event.has("lastSrc") || event.has("lastWatchEpisodeName"))
                        && get("watch:$key") != null) return
                }
                "watch:$key"
            }
            else -> return
        }
        store(slot, event)
    }

    private fun store(slot: String, event: JSONObject) {
        if (version(event) > versionAt(slot)) data.edit().putString(slot, event.toString()).apply()
    }

    @Synchronized
    fun position(id: Int, rule: String, src: String, road: Int, ep: Int): Long {
        val k = key(rule, id)
        val e = get("episode:$ep:$k") ?: return 0
        if (!visible(k, e) || e.optInt("road") != road || e.str("lastSrc", src) != src) return 0
        return e.optLong("progressMs").coerceAtLeast(0)
    }

    @Synchronized
    fun watches(): List<Watch> = data.all.keys.asSequence().filter { it.startsWith("watch:") }.mapNotNull { slot ->
        val k = slot.removePrefix("watch:")
        val watch = get(slot) ?: return@mapNotNull null
        if (!visible(k, watch)) return@mapNotNull null
        val ep = watch.getInt("episode")
        // A synced watch state and its progress can arrive in separate events.
        val at = get("episode:$ep:$k")?.takeIf {
            visible(k, it) && (watch.str("lastSrc").isEmpty() || it.str("lastSrc", watch.str("lastSrc")) == watch.str("lastSrc"))
        }
        val progress = at ?: watch
        val page = watch.str("episodePageUrl", progress.str("episodePageUrl"))
        Watch(k, Subject.from(watch.getJSONObject("bangumiItem")), watch.getString("adapterName"),
            watch.str("lastSrc", progress.str("lastSrc")), page, progress.optInt("road", watch.optInt("road")),
            ep, watch.str("lastWatchEpisodeName", progress.str("lastWatchEpisodeName", "第 $ep 集")),
            watch.getLong("updatedAt"), progress.optLong("progressMs").coerceAtLeast(0L),
            progress.str("roadName", watch.str("roadName")), watch.str("categoryName", progress.str("categoryName")),
            page.isNotBlank() && watch.str("deviceId") == device && watch.str("episodePageUrl") == page)
    }.sortedByDescending { it.time }.toList()

    @Synchronized
    fun upload(): String = data.all.asSequence().filter { it.key != "deviceId" && it.value is String }
        .map { JSONObject(it.value as String) }
        .filter { it.str("deviceId") == device && !it.has("_version") }
        .distinctBy { it.str("eventId") }.sortedBy { it.optLong("seq") }
        .joinToString("\n") { it.toString() }

    fun importSnapshot(snapshot: JSONObject) {
        require(snapshot.getInt("schemaVersion") == 1)
        fun event(op: String, ver: String, fallback: Long = 0L): JSONObject = JSONObject()
            .put("op", op).put("updatedAt", ver.substringBefore('|').toLongOrNull() ?: fallback)
            .put("eventId", "snapshot").put("_version", ver)
        snapshot.str("clearVersion").takeIf { it.isNotBlank() }?.let { merge(event("clearAll", it)) }
        snapshot.optJSONObject("deletedVersions")?.fields()?.forEach { (k, v) ->
            merge(event("deleteHistory", v).put("entityKey", k))
        }
        for (item in snapshot.getJSONArray("histories").objects()) {
            if (item.str("entryKind") == "offline") continue
            val subject = item.getJSONObject("bangumiItem")
            val rule = item.getString("adapterName")
            val id = key(rule, subject.getInt("id"))
            val old = id.removeSuffix("::online")
            val time = item.getLong("lastWatchTime")
            val versions = snapshot.optJSONObject("itemVersions")
            val version = versions?.str(id, versions.str(old)).orEmpty()
            fun details(e: JSONObject, ep: Int) = e.put("adapterName", rule).put("bangumiItem", subject).put("episode", ep)
            merge(details(event("upsertWatchState", version, time), item.getInt("lastWatchEpisode"))
                .put("lastSrc", item.str("lastSrc")).put("episodePageUrl", item.str("episodePageUrl"))
                .put("lastWatchEpisodeName", item.str("lastWatchEpisodeName")))
            val progressMap = snapshot.optJSONObject("progressVersions")
            val progressVersions = progressMap?.optJSONObject(id) ?: progressMap?.optJSONObject(old)
            val progresses = item.getJSONObject("progresses")
            progresses.keys().forEach { number ->
                val p = progresses.getJSONObject(number)
                val stamp = p.optLong("updatedAtMs").takeIf { it > 0 } ?: time
                val v = progressVersions?.str(number).orEmpty()
                merge(details(event("upsertProgress", v, stamp), p.getInt("episode"))
                    .put("road", p.optInt("road")).put("progressMs", p.optLong("progressMs")))
            }
        }
    }

    private fun shieldEntries() = shields.all.values.map { JSONObject(it as String) }
    fun filters() = shieldEntries().filterNot { it.optBoolean("deleted") }.map { it.getString("rule") }

    @Synchronized
    fun changeFilter(raw: String, deleted: Boolean) {
        val word = raw.trim()
        require(word.length in 1..64)
        val stamp = maxOf(System.currentTimeMillis(), (shieldEntries().maxOfOrNull { it.optLong("updatedAt") } ?: 0L) + 1)
        shields.edit().putString(word, JSONObject().put("rule", word).put("deleted", deleted)
            .put("deviceId", shieldId).put("updatedAt", stamp).toString()).apply()
    }

    @Synchronized
    fun mergeFilters(state: JSONObject) {
        require(state.getInt("version") == 1)
        val order = compareBy<JSONObject>({ it.getLong("updatedAt") }, { it.getString("deviceId") },
            { it.getBoolean("deleted") })
        for (entry in state.getJSONArray("entries").objects()) {
            val word = entry.getString("rule")
            require(word.length in 1..64)
            val current = shields.getString(word, null)?.let(::JSONObject)
            if (current == null || order.compare(entry, current) > 0)
                shields.edit().putString(word, entry.toString()).apply()
        }
    }
    fun exportFilters() = JSONObject().put("version", 1).put("entries", JSONArray(shieldEntries())).toString()
}

fun Screen.editFilters(done: () -> Unit) {
    val words = library.filters()
    pick("弹幕屏蔽词", listOf("添加关键词") + words.map { "移除   $it" }) { index ->
        if (index == 0) form("添加关键词", listOf("屏蔽包含以下内容的弹幕" to ""), pinyin = setOf(0)) {
            if (it.first().trim().length !in 1..64) { tv.toast("请输入 1 至 64 个字符"); return@form }
            library.changeFilter(it.first(), false)
            done()
            tv.autoSync()
        } else {
            library.changeFilter(words[index-1], true)
            done()
            tv.autoSync()
        }
    }
}

class HistoryPage(tv: MainActivity) : Screen(tv) {
    private val body = shell(Tab.HISTORY)
    private val status = label("", 14, SOFT)
    private val clear = chip("清空") {
        confirm("确定清空所有观看记录？同步时也会清空云端记录") {
            library.remove(null)
            refresh()
            tv.autoSync()
        }
    }
    private val grid = Tiles<Watch>(this, 3, { entry, old ->
        tile("${entry.subject.title}\n${entry.rule}  ·  ${entry.name}  ·  ${clockText(entry.position)}", old, true)
    }) { _, entry ->
        pick(entry.subject.title, listOf("继续播放", "查看详情", "删除记录")) {
            when (it) {
                0 -> tv.push(Sources(tv, entry.subject, entry))
                1 -> tv.push(Detail(tv, entry.subject))
                2 -> confirm("删除这条观看记录？") { library.remove(entry); refresh(); tv.autoSync() }
            }
        }
    }
    override fun start() {
        val header = row()
        header.put(status, 0, dp(42), 1f)
        header.put(clear)
        body.put(header, MATCH, dp(56))
        linkRow(header, first = true)
        body.put(grid, MATCH, 0, 1f)
        grid.above = { clear }
        refresh()
    }
    override fun revealed(page: Screen) { refresh() }
    fun refresh() {
        val selected = grid.selectedItemPosition
        scope.launch {
            val records = withContext(Dispatchers.IO) { library.watches() }
            status.text = if (records.isEmpty()) "暂无观看记录" else "最近观看"
            grid.replace(records, selected)
        }
    }
}
